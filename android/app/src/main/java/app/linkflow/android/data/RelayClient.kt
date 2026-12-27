package app.linkflow.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * クラウド中継サーバーとの WebSocket 接続、E2E 暗号化通信、
 * 双方向 HTTP トンネル（512 KiB チャンク分割）、PC 画面フレーム中継を担うクライアント。
 */
class RelayClient(
    private val relayUrl: String,
    private val authToken: String,
    private val tlsIdentityProvider: () -> TlsHelper.DeviceTlsIdentity,
    private val localPortProvider: () -> Int,
    private val onWsJsonReceived: (String) -> Unit,
    private val onScreenFrameReceived: (ByteArray) -> Unit = {},
    private val onPeerOnlineChanged: (Boolean) -> Unit = {},
    private val onStatusChanged: (RelayStatus) -> Unit = {},
    private val relayHttpClientFactory: () -> OkHttpClient = {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    },
    private val sharedRelayHttpClient: OkHttpClient? = null,
    private val sharedLocalClientProvider: ((String) -> OkHttpClient)? = null,
    private val powerProfileProvider: () -> PowerProfile = { PowerProfile() },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    /** 外出先の通信の利用資格ヘッダー（X-LinkFlow-Entitlement）の値。資格がなければ null（ヘッダーを付けない） */
    private val entitlementHeaderProvider: () -> String? = { null },
    /** WebRTC P2P の実体を作る。null なら P2P は使わない（テスト・未対応環境） */
    p2pHostFactory: ((P2pHostEvents) -> P2pHost)? = null,
    /** P2P が開いた・閉じた（開いている間は、内部多重化フレームを中継ではなく P2P で送る） */
    private val onP2pOpenChanged: (Boolean) -> Unit = {},
    p2pScheduler: P2pScheduler = P2pScheduler.system(),
    /** "pair" ならペアリング用の接続（URL に purpose=pair を付け、利用資格ヘッダーは付けない）。通常は null */
    private val purpose: String? = null,
) {

    enum class RelayState {
        DISABLED,
        IDLE,
        CONNECTING,
        WAITING_PEER,
        CONNECTED,
        ERROR,
    }

    data class RelayStatus(
        val state: RelayState = RelayState.IDLE,
        val peerOnline: Boolean = false,
        val error: String? = null,
    )

    data class RelayHttpResponse(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private class PendingOutboundHttp(
        val id: String,
        val deferred: CompletableDeferred<RelayHttpResponse> = CompletableDeferred(),
    ) {
        @Volatile
        var status: Int = 500

        @Volatile
        var headers: Map<String, String> = emptyMap()
        val bodyOut = ByteArrayOutputStream()
        val lock = Any()

        /** このリクエストの断片を P2P で送っているか（途中で経路が変わると順序が崩れるので、始めた経路に固定する） */
        @Volatile
        var viaP2p: Boolean = false
    }

    private class InboundHttpSession(
        val id: String,
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val contentLength: Long,
        val bodyChannel: Channel<ByteArray>? = null,
        val bufferedBody: ByteArrayOutputStream? = null,
        var job: Job? = null,
        /** 応答の断片を P2P で送っているか */
        @Volatile var viaP2p: Boolean = false,
    )

    companion object {
        private const val PING_INTERVAL_MS = 30_000L
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val HTTP_TUNNEL_TIMEOUT_MS = 60_000L
        private const val MAX_WS_QUEUE_BYTES = 4L * 1024L * 1024L
        private const val MAX_BUFFERED_BODY_BYTES = 32 * 1024 * 1024
        private const val MAX_CONCURRENT_INBOUND_HTTP = 16

        /** P2P の送信待ちがこれを超えたら、HTTP の断片を送る側は待つ（中継の MAX_WS_QUEUE_BYTES に相当） */
        private const val MAX_P2P_BUFFERED_BYTES = 512L * 1024L

        private val HOP_BY_HOP_HEADERS = setOf(
            "host",
            "connection",
            "content-length",
            "transfer-encoding",
            "keep-alive",
            "upgrade",
            "te",
            "trailer",
            "proxy-authorization",
            "proxy-connection",
        )

        const val PURPOSE_PAIR = "pair"

        fun buildRelayWsUrl(rawHttpUrl: String, roomId: String, purpose: String? = null): String {
            val normalized = Protocol.normalizeHttpUrl(rawHttpUrl)?.trimEnd('/')
                ?: throw IllegalArgumentException("中継サーバー URL が不正です: $rawHttpUrl")
            val wsBase = when {
                normalized.startsWith("https://", ignoreCase = true) ->
                    "wss://" + normalized.substring(8)
                normalized.startsWith("http://", ignoreCase = true) ->
                    "ws://" + normalized.substring(7)
                else -> throw IllegalArgumentException("中継サーバー URL のスキームが不正です")
            }
            val purposeQuery = purpose?.takeIf { it.isNotBlank() }?.let { "&purpose=$it" }.orEmpty()
            return "$wsBase/ws?room=$roomId&role=android$purposeQuery"
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outboundHttpMap = ConcurrentHashMap<String, PendingOutboundHttp>()
    private val inboundHttpMap = ConcurrentHashMap<String, InboundHttpSession>()
    private val stopped = AtomicBoolean(false)
    private val sendLock = Any()
    private val pingWakeSignal = Channel<Unit>(Channel.CONFLATED)

    /** P2P で受け取ったフレームを順番どおりに処理するための待ち行列（WebRTC のスレッドを塞がないため） */
    private val p2pInbound = Channel<ByteArray>(Channel.UNLIMITED)

    /** WebRTC P2P。開いている間は内部多重化フレームを中継ではなくこちらで送る（失敗したら中継で送り直す） */
    private val p2pLink: P2pLink? = p2pHostFactory?.let { factory ->
        P2pLink(
            createHost = factory,
            sendSignal = { payload ->
                // シグナリングは常に中継経由（P2P が開いていても P2P には載せない）
                sendRelayFrame(RelayCrypto.packFrame(RelayCrypto.FRAME_WEBRTC_SIGNAL, payload))
            },
            onFrame = { frame -> p2pInbound.trySend(frame) },
            onOpenChanged = { open ->
                if (!open) {
                    // 途中で切れた P2P に載せていた HTTP は届かないので、中継で組み直せるよう失敗させる
                    failP2pTunnels("P2P の接続が切れました")
                }
                onP2pOpenChanged(open)
            },
            scheduler = p2pScheduler,
        )
    }

    init {
        if (p2pLink != null) {
            scope.launch {
                for (frame in p2pInbound) {
                    val inner = runCatching { RelayCrypto.unpackFrame(frame) }.getOrNull() ?: continue
                    // 0x20 は中継経由でしか受け付けない（P2P 側から来たものは無視）
                    if (inner.type == RelayCrypto.FRAME_WEBRTC_SIGNAL) continue
                    runCatching { dispatchInboundFrame(inner) }
                }
            }
        }
    }

    @Volatile
    private var lastActivityMs: Long = nowProvider()

    @Volatile
    private var activeWebSocket: WebSocket? = null

    /** 現在の WebSocket 接続に紐づく E2E セッション（接続ごとに新しい nonce で作り直す） */
    @Volatile
    private var session: RelayCrypto.RelaySession? = null

    /** 中継サーバーが報告する相手のオンライン状態（ハンドシェイク完了とは別） */
    @Volatile
    private var relayPeerOnline: Boolean = false

    @Volatile
    private var currentStatus = RelayStatus()

    /** 中継が 402（利用資格なし）を返したか。true の間は短い間隔で再試行しない */
    @Volatile
    var entitlementRequired: Boolean = false
        private set

    private var cachedLocalFingerprint: String? = null
    private var cachedLocalClient: OkHttpClient? = null

    /** 中継・P2P でファイルなどを送受信している最中か（途中で経路を切り替えないため） */
    fun hasActiveTransfers(): Boolean = outboundHttpMap.isNotEmpty() || inboundHttpMap.isNotEmpty()

    /** 相手がオンラインで、かつ E2E ハンドシェイクが完了している（= 通信可能）か */
    fun isPeerOnline(): Boolean = currentStatus.peerOnline && activeWebSocket != null

    fun currentStatus(): RelayStatus = currentStatus

    /** いま内部多重化フレームを P2P で送っているか */
    fun isP2pOpen(): Boolean = p2pLink?.isOpen() == true

    /** 画面点灯や省電力モード切替時に ping 待機時間を即座に再評価する。 */
    fun notifyPowerProfileChanged() {
        pingWakeSignal.trySend(Unit)
    }

    /**
     * 中継 WebSocket へ接続し、切断されるまで待機する。
     * 接続確立まで成功した場合は true、初期接続に失敗した場合は false を返す。
     */
    suspend fun connectAndWait(): Boolean {
        if (stopped.get()) return false
        val keys = runCatching { RelayCrypto.deriveKeys(authToken) }.getOrElse { err ->
            updateStatus(RelayStatus(RelayState.ERROR, false, err.message))
            return false
        }
        val wsUrl = runCatching { buildRelayWsUrl(relayUrl, keys.roomId, purpose) }.getOrElse { err ->
            updateStatus(RelayStatus(RelayState.ERROR, false, err.message))
            return false
        }

        // 接続ごとに新しい 32 バイト nonce でセッションを作る（再接続で必ず変わる）
        val newSession = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_ANDROID,
        )
        this.session = newSession
        this.relayPeerOnline = false

        entitlementRequired = false
        updateStatus(RelayStatus(RelayState.CONNECTING, false, null))

        val openedDeferred = CompletableDeferred<Boolean>()
        val closedDeferred = CompletableDeferred<Unit>()
        var pingJob: Job? = null
        val ownsClient = sharedRelayHttpClient == null
        val client = sharedRelayHttpClient ?: relayHttpClientFactory()

        val request = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer ${keys.authProof}")
            .apply {
                // ペアリング用は無料。利用資格ヘッダーは付けない
                if (purpose != PURPOSE_PAIR) {
                    entitlementHeaderProvider()?.let { header(Entitlement.HEADER_NAME, it) }
                }
            }
            .build()

        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (stopped.get()) {
                        webSocket.close(1000, "client_stopped")
                        openedDeferred.complete(false)
                        closedDeferred.complete(Unit)
                        return
                    }
                    activeWebSocket = webSocket
                    lastActivityMs = nowProvider()
                    updateStatus(RelayStatus(RelayState.WAITING_PEER, peerOnline = false, error = null))
                    pingJob = scope.launch {
                        while (isActive) {
                            val intervalMs = BatteryOptimizationPolicy.resolveRelayPingIntervalMs(
                                powerProfileProvider(),
                                relayPeerOnline,
                            )
                            val elapsedMs = (nowProvider() - lastActivityMs).coerceAtLeast(0L)
                            val waitMs = (intervalMs - elapsedMs).coerceAtLeast(1_000L)
                            withTimeoutOrNull(waitMs) { pingWakeSignal.receive() }
                            if (!isActive) break
                            val currentIntervalMs = BatteryOptimizationPolicy.resolveRelayPingIntervalMs(
                                powerProfileProvider(),
                                relayPeerOnline,
                            )
                            val nowMs = nowProvider()
                            if (BatteryOptimizationPolicy.shouldSendIdlePing(lastActivityMs, nowMs, currentIntervalMs)) {
                                if (webSocket.send("ping")) {
                                    lastActivityMs = nowMs
                                }
                            }
                        }
                    }
                    openedDeferred.complete(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastActivityMs = nowProvider()
                    if (text == "pong") return
                    val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                    if (json.optString("relay") == "status") {
                        val online = json.optBoolean("peerOnline", false)
                        val changed = relayPeerOnline != online
                        relayPeerOnline = online
                        if (online) {
                            // 相手がオンラインになったら HELLO を送ってハンドシェイクを始める
                            webSocket.send(newSession.createHello().toByteString())
                        } else {
                            // 相手が落ちたらセッションを破棄（古い鍵・相手 nonce は使い回さない）
                            newSession.dropSession()
                        }
                        if (changed) {
                            pingWakeSignal.trySend(Unit)
                        }
                        refreshConnectivity(newSession)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    lastActivityMs = nowProvider()
                    val packet = bytes.toByteArray()
                    if (RelayCrypto.looksLikeHello(packet)) {
                        val result = newSession.handleHello(packet)
                        if (!result.valid) return
                        result.reply?.let { webSocket.send(it.toByteString()) }
                        if (result.newSession) {
                            // 新セッションに切り替わったので、旧セッションの途中経過は破棄する
                            failPendingTunnels("E2E セッションが切り替わりました")
                        }
                        refreshConnectivity(newSession)
                        return
                    }
                    val plaintext = runCatching { newSession.decrypt(packet) }.getOrNull()
                        ?: return
                    val frame = runCatching { RelayCrypto.unpackFrame(plaintext) }.getOrNull()
                        ?: return
                    dispatchInboundFrame(frame)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    handleSocketGone(webSocket, pingJob, errorMessage = null)
                    openedDeferred.complete(false)
                    closedDeferred.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    // 402 は資格がないという意味（docs/protocol.md 12 節）。ネットワーク障害とは分けて扱う
                    val denied = response?.code == Entitlement.HTTP_STATUS_REQUIRED
                    if (denied) entitlementRequired = true
                    handleSocketGone(
                        webSocket,
                        pingJob,
                        errorMessage = if (denied) Entitlement.REQUIRED_MESSAGE else t.message,
                    )
                    openedDeferred.complete(false)
                    closedDeferred.complete(Unit)
                }
            },
        )

        val opened = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { openedDeferred.await() } ?: false
        if (!opened) {
            ws.cancel()
            if (ownsClient) {
                client.dispatcher.executorService.shutdown()
            }
            return false
        }

        closedDeferred.await()
        if (ownsClient) {
            client.dispatcher.executorService.shutdown()
        }
        return true
    }

    fun close() {
        if (!stopped.compareAndSet(false, true)) return
        val wasPeerOnline = currentStatus.peerOnline
        // WebSocket を閉じる前に、P2P の close を中継経由で相手へ知らせる
        p2pLink?.dispose()
        p2pInbound.close()
        activeWebSocket?.close(1000, "client_closed")
        activeWebSocket = null
        relayPeerOnline = false
        session?.dropSession()
        failPendingTunnels("クラウド中継を終了しました")
        updateStatus(RelayStatus(RelayState.IDLE, peerOnline = false, error = null))
        if (wasPeerOnline) {
            onPeerOnlineChanged(false)
        }
        scope.cancel()
    }

    fun sendWsJson(jsonText: String): Boolean {
        if (!isPeerOnline()) return false
        val frame = RelayCrypto.packFrame(
            RelayCrypto.FRAME_WS_JSON,
            jsonText.toByteArray(StandardCharsets.UTF_8),
        )
        return sendEncryptedFrame(frame)
    }

    fun sendScreenControl(action: String, quality: String = Protocol.SCREEN_QUALITY_LOW): Boolean {
        if (!isPeerOnline()) return false
        val json = JSONObject()
            .put("action", action)
            .put("quality", Protocol.normalizeScreenQuality(quality))
            .toString()
        val frame = RelayCrypto.packFrame(
            RelayCrypto.FRAME_PC_SCREEN_CTRL,
            json.toByteArray(StandardCharsets.UTF_8),
        )
        return sendEncryptedFrame(frame)
    }

    suspend fun sendHttpRequest(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        contentLength: Long = -1L,
        bodyStreamProvider: (() -> InputStream?)? = null,
        timeoutMs: Long = HTTP_TUNNEL_TIMEOUT_MS,
    ): RelayHttpResponse = withContext(Dispatchers.IO) {
        if (!isPeerOnline()) {
            throw IOException("クラウド中継で PC に接続されていません")
        }
        val id = UUID.randomUUID().toString()
        val pending = PendingOutboundHttp(id)
        pending.viaP2p = p2pLink?.isOpen() == true
        outboundHttpMap[id] = pending

        try {
            val startJson = JSONObject().apply {
                put("id", id)
                put("method", method.uppercase())
                put("path", path)
                put("headers", JSONObject().apply {
                    headers.forEach { (k, v) -> put(k, v) }
                })
                if (contentLength >= 0L) {
                    put("contentLength", contentLength)
                }
            }.toString()

            val startFrame = RelayCrypto.packFrame(
                RelayCrypto.FRAME_HTTP_REQ_START,
                startJson.toByteArray(StandardCharsets.UTF_8),
            )
            if (!sendPinned(startFrame, pending.viaP2p)) {
                throw IOException("中継 WebSocket への送信に失敗しました")
            }

            if (bodyStreamProvider != null) {
                val input = bodyStreamProvider()
                    ?: throw IOException("送信データのストリームを開けませんでした")
                input.use { stream ->
                    val buf = ByteArray(RelayCrypto.MAX_HTTP_CHUNK_BYTES)
                    while (true) {
                        val read = stream.read(buf)
                        if (read < 0) break
                        if (read == 0) continue
                        waitForSendQueue(pending.viaP2p)
                        val chunk = if (read == buf.size) buf else buf.copyOf(read)
                        val chunkFrame = RelayCrypto.packHttpChunkFrame(
                            RelayCrypto.FRAME_HTTP_REQ_CHUNK,
                            id,
                            chunk,
                        )
                        if (!sendPinned(chunkFrame, pending.viaP2p)) {
                            throw IOException("中継 HTTP チャンクの送信に失敗しました")
                        }
                    }
                }
            }

            val endJson = JSONObject().put("id", id).toString()
            val endFrame = RelayCrypto.packFrame(
                RelayCrypto.FRAME_HTTP_REQ_END,
                endJson.toByteArray(StandardCharsets.UTF_8),
            )
            if (!sendPinned(endFrame, pending.viaP2p)) {
                throw IOException("中継 HTTP リクエスト完了通知の送信に失敗しました")
            }

            withTimeout(timeoutMs) {
                pending.deferred.await()
            }
        } finally {
            outboundHttpMap.remove(id)
        }
    }

    /**
     * 「相手オンライン」かつ「ハンドシェイク完了」のときだけ通信可能（CONNECTED）とみなし、状態と通知を更新する。
     */
    private fun refreshConnectivity(target: RelayCrypto.RelaySession) {
        if (session !== target || activeWebSocket == null) return
        val usable = relayPeerOnline && target.isEstablished
        val prev = currentStatus.peerOnline
        updateStatus(
            RelayStatus(
                state = if (usable) RelayState.CONNECTED else RelayState.WAITING_PEER,
                peerOnline = usable,
                error = null,
            ),
        )
        if (!usable && prev) {
            p2pLink?.onRelayDown()
            failPendingTunnels("相手 PC が中継から切断されました")
        }
        if (prev != usable) {
            onPeerOnlineChanged(usable)
            // 中継で話せるようになったら、P2P を試す（p2p_hello を送る）
            if (usable) p2pLink?.onRelayReady()
        }
    }

    private fun handleSocketGone(webSocket: WebSocket, pingJob: Job?, errorMessage: String?) {
        pingJob?.cancel()
        if (activeWebSocket === webSocket) {
            // 中継が切れるとシグナリングも送れないので、P2P も閉じる
            p2pLink?.onRelayDown()
        }
        if (activeWebSocket === webSocket) {
            activeWebSocket = null
            relayPeerOnline = false
            session?.dropSession()
        }
        val wasPeerOnline = currentStatus.peerOnline
        failPendingTunnels(errorMessage ?: "クラウド中継から切断されました")
        updateStatus(
            RelayStatus(
                state = if (errorMessage != null) RelayState.ERROR else RelayState.IDLE,
                peerOnline = false,
                error = errorMessage,
            ),
        )
        if (wasPeerOnline) {
            onPeerOnlineChanged(false)
        }
    }

    private fun failPendingTunnels(reason: String) {
        val err = IOException(reason)
        outboundHttpMap.values.forEach { pending ->
            pending.deferred.completeExceptionally(err)
        }
        outboundHttpMap.clear()

        inboundHttpMap.values.forEach { session ->
            session.bodyChannel?.close(err)
            session.job?.cancel()
        }
        inboundHttpMap.clear()
    }

    /** P2P で送っている HTTP だけを失敗させる（P2P が切れたとき。中継に載せている HTTP はそのまま続ける） */
    private fun failP2pTunnels(reason: String) {
        val err = IOException(reason)
        outboundHttpMap.entries.removeIf { (_, pending) ->
            if (pending.viaP2p) {
                pending.deferred.completeExceptionally(err)
                true
            } else {
                false
            }
        }
        inboundHttpMap.entries.removeIf { (_, session) ->
            if (session.viaP2p) {
                session.bodyChannel?.close(err)
                session.job?.cancel()
                true
            } else {
                false
            }
        }
    }

    private suspend fun waitForSendQueue(viaP2p: Boolean = false) {
        while (true) {
            if (viaP2p) {
                val link = p2pLink ?: throw IOException("P2P が切断されました")
                if (!link.isOpen()) throw IOException("P2P が切断されました")
                if (link.bufferedAmount() <= MAX_P2P_BUFFERED_BYTES) return
            } else {
                val ws = activeWebSocket ?: throw IOException("中継 WebSocket が切断されました")
                if (ws.queueSize() <= MAX_WS_QUEUE_BYTES) return
            }
            delay(20L)
        }
    }

    /**
     * 内部多重化フレームを送る。P2P が開いていればそちらへ、送れなければ（または開いていなければ）中継へ送る。
     * HTTP のように断片の順序が大事なものは [sendPinned] で経路を固定する。
     */
    private fun sendEncryptedFrame(plaintextFrame: ByteArray): Boolean {
        if (p2pLink?.send(plaintextFrame) == true) return true
        return sendRelayFrame(plaintextFrame)
    }

    /** 経路を固定して送る（P2P 固定で P2P が閉じていたら false。中継固定は中継だけで送る） */
    private fun sendPinned(plaintextFrame: ByteArray, viaP2p: Boolean): Boolean =
        if (viaP2p) p2pLink?.send(plaintextFrame) == true else sendRelayFrame(plaintextFrame)

    /** 中継（E2E v2 暗号化した WebSocket）へ送る。シグナリング（0x20）は必ずこちら */
    private fun sendRelayFrame(plaintextFrame: ByteArray): Boolean = synchronized(sendLock) {
        val ws = activeWebSocket ?: return@synchronized false
        val c = session ?: return@synchronized false
        // セッション未確立の場合 encrypt が例外を投げるので false（静的鍵では暗号化しない）
        val encrypted = runCatching { c.encrypt(plaintextFrame) }.getOrNull() ?: return@synchronized false
        ws.send(encrypted.toByteString(0, encrypted.size)).also { sent ->
            if (sent) {
                lastActivityMs = nowProvider()
            }
        }
    }

    private fun updateStatus(status: RelayStatus) {
        currentStatus = status
        onStatusChanged(status)
    }

    private fun dispatchInboundFrame(frame: RelayCrypto.RelayFrame) {
        when (frame.type) {
            RelayCrypto.FRAME_WS_JSON -> {
                val text = String(frame.payload, StandardCharsets.UTF_8)
                onWsJsonReceived(text)
            }
            RelayCrypto.FRAME_PC_SCREEN_FRAME -> {
                onScreenFrameReceived(frame.payload)
            }
            RelayCrypto.FRAME_HTTP_REQ_START -> handleInboundHttpStart(frame.payload)
            RelayCrypto.FRAME_HTTP_REQ_CHUNK -> handleInboundHttpChunk(frame.payload)
            RelayCrypto.FRAME_HTTP_REQ_END -> handleInboundHttpEnd(frame.payload)
            RelayCrypto.FRAME_HTTP_RES_START -> handleOutboundHttpResStart(frame.payload)
            RelayCrypto.FRAME_HTTP_RES_CHUNK -> handleOutboundHttpResChunk(frame.payload)
            RelayCrypto.FRAME_HTTP_RES_END -> handleOutboundHttpResEnd(frame.payload)
            RelayCrypto.FRAME_HTTP_ERR -> handleOutboundHttpErr(frame.payload)
            // 中継経由で届いたときだけここへ来る（P2P 側から来た 0x20 は p2pInbound の処理で捨てる）
            RelayCrypto.FRAME_WEBRTC_SIGNAL -> p2pLink?.handleSignal(frame.payload)
        }
    }

    // ===== Outbound HTTP response handling (PC -> Android) =====

    private fun handleOutboundHttpResStart(payload: ByteArray) {
        val json = runCatching { JSONObject(String(payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        val id = json.optString("id").trim()
        val pending = outboundHttpMap[id] ?: return
        val status = json.optInt("status", 200)
        val headersObj = json.optJSONObject("headers")
        val headers = buildMap {
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, headersObj.optString(k))
                }
            }
        }
        pending.status = status
        pending.headers = headers
    }

    private fun handleOutboundHttpResChunk(payload: ByteArray) {
        val chunk = runCatching { RelayCrypto.unpackHttpChunkPayload(payload) }.getOrNull() ?: return
        val pending = outboundHttpMap[chunk.id] ?: return
        synchronized(pending.lock) {
            if (pending.bodyOut.size() + chunk.data.size > MAX_BUFFERED_BODY_BYTES) {
                pending.deferred.completeExceptionally(IOException("レスポンスサイズが上限を超えました"))
                outboundHttpMap.remove(chunk.id)
                return
            }
            pending.bodyOut.write(chunk.data)
        }
    }

    private fun handleOutboundHttpResEnd(payload: ByteArray) {
        val json = runCatching { JSONObject(String(payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        val id = json.optString("id").trim()
        val pending = outboundHttpMap.remove(id) ?: return
        val bodyBytes = synchronized(pending.lock) {
            pending.bodyOut.toByteArray().also { pending.bodyOut.reset() }
        }
        pending.deferred.complete(
            RelayHttpResponse(
                status = pending.status,
                headers = pending.headers,
                body = bodyBytes,
            ),
        )
    }

    private fun handleOutboundHttpErr(payload: ByteArray) {
        val json = runCatching { JSONObject(String(payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        val id = json.optString("id").trim()
        val msg = json.optString("message").ifBlank { "中継 HTTP エラー" }
        val pending = outboundHttpMap.remove(id) ?: return
        pending.deferred.completeExceptionally(IOException(msg))
    }

    // ===== Inbound HTTP forwarding (PC -> Android LocalHttpServer) =====

    private fun handleInboundHttpStart(payload: ByteArray) {
        val json = runCatching { JSONObject(String(payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        val id = json.optString("id").trim()
        val method = json.optString("method", "GET").trim().uppercase()
        val path = json.optString("path").trim()
        if (id.isEmpty() || !path.startsWith("/")) {
            if (id.isNotEmpty()) sendHttpError(id, "不正な HTTP リクエストです")
            return
        }
        if (inboundHttpMap.size >= MAX_CONCURRENT_INBOUND_HTTP) {
            sendHttpError(id, "同時 HTTP リクエスト数の上限を超えました")
            return
        }

        val headersObj = json.optJSONObject("headers")
        val headers = buildMap {
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, headersObj.optString(k))
                }
            }
        }
        val contentLength = if (json.has("contentLength") && !json.isNull("contentLength")) {
            json.optLong("contentLength", -1L)
        } else {
            -1L
        }

        val needsBody = method != "GET" && method != "HEAD" && method != "DELETE"
        if (needsBody && contentLength > 0L) {
            val channel = Channel<ByteArray>(Channel.UNLIMITED)
            val session = InboundHttpSession(
                id = id,
                method = method,
                path = path,
                headers = headers,
                contentLength = contentLength,
                bodyChannel = channel,
            )
            inboundHttpMap[id] = session
            session.job = scope.launch {
                executeLocalHttpForward(session)
            }
        } else {
            val session = InboundHttpSession(
                id = id,
                method = method,
                path = path,
                headers = headers,
                contentLength = contentLength,
                bufferedBody = if (needsBody && contentLength < 0L) ByteArrayOutputStream() else null,
            )
            inboundHttpMap[id] = session
        }
    }

    private fun handleInboundHttpChunk(payload: ByteArray) {
        val chunk = runCatching { RelayCrypto.unpackHttpChunkPayload(payload) }.getOrNull() ?: return
        val session = inboundHttpMap[chunk.id] ?: return
        val channel = session.bodyChannel
        if (channel != null) {
            channel.trySend(chunk.data)
            return
        }
        val buf = session.bufferedBody ?: return
        synchronized(buf) {
            if (buf.size() + chunk.data.size > MAX_BUFFERED_BODY_BYTES) {
                inboundHttpMap.remove(chunk.id)
                sendHttpError(chunk.id, "リクエストボディが上限を超えました")
                return
            }
            buf.write(chunk.data)
        }
    }

    private fun handleInboundHttpEnd(payload: ByteArray) {
        val json = runCatching { JSONObject(String(payload, StandardCharsets.UTF_8)) }.getOrNull() ?: return
        val id = json.optString("id").trim()
        val session = inboundHttpMap[id] ?: return
        val channel = session.bodyChannel
        if (channel != null) {
            channel.close()
        } else {
            inboundHttpMap.remove(id)
            scope.launch {
                executeLocalHttpForward(session)
            }
        }
    }

    private suspend fun executeLocalHttpForward(session: InboundHttpSession) {
        // 応答の断片は、始めた時点の経路に固定する（P2P で始めて途中で切れたら失敗させ、中継の HTTP_ERR で知らせる）
        val viaP2p = p2pLink?.isOpen() == true
        session.viaP2p = viaP2p
        fun sendResponseFrame(frame: ByteArray) {
            val sent = sendPinned(frame, viaP2p)
            if (!sent && viaP2p) throw IOException("P2P が切断されました")
        }
        try {
            val port = localPortProvider()
            if (port <= 0) {
                sendHttpError(session.id, "ローカル HTTPS サーバーが未起動です")
                return
            }
            val identity = tlsIdentityProvider()
            val localClient = getPinnedLocalClient(identity.fingerprint)
            val contentTypeHeader = session.headers.entries
                .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                ?.value

            val requestBody: RequestBody? = when {
                session.method == "GET" || session.method == "HEAD" || session.method == "DELETE" -> null
                session.bodyChannel != null -> object : RequestBody() {
                    override fun contentType() = contentTypeHeader?.toMediaTypeOrNull()
                    override fun contentLength(): Long = session.contentLength
                    override fun writeTo(sink: BufferedSink) {
                        runBlocking {
                            for (chunk in session.bodyChannel) {
                                sink.write(chunk)
                            }
                        }
                    }
                }
                session.bufferedBody != null -> {
                    val bytes = synchronized(session.bufferedBody) { session.bufferedBody.toByteArray() }
                    bytes.toRequestBody(contentTypeHeader?.toMediaTypeOrNull())
                }
                else -> ByteArray(0).toRequestBody(contentTypeHeader?.toMediaTypeOrNull())
            }

            val reqBuilder = Request.Builder()
                .url("https://127.0.0.1:$port${session.path}")
                .method(session.method, requestBody)
            session.headers.forEach { (k, v) ->
                if (k.lowercase() !in HOP_BY_HOP_HEADERS) {
                    reqBuilder.header(k, v)
                }
            }

            localClient.newCall(reqBuilder.build()).execute().use { resp ->
                val respHeadersJson = headersToJson(resp.headers)
                val respContentLength = resp.body?.contentLength() ?: -1L
                val startJson = JSONObject().apply {
                    put("id", session.id)
                    put("status", resp.code)
                    put("headers", respHeadersJson)
                    if (respContentLength >= 0L) {
                        put("contentLength", respContentLength)
                    }
                }.toString()
                sendResponseFrame(
                    RelayCrypto.packFrame(
                        RelayCrypto.FRAME_HTTP_RES_START,
                        startJson.toByteArray(StandardCharsets.UTF_8),
                    ),
                )

                val bodyStream = resp.body?.byteStream()
                if (bodyStream != null) {
                    bodyStream.use { stream ->
                        val buf = ByteArray(RelayCrypto.MAX_HTTP_CHUNK_BYTES)
                        while (true) {
                            val read = stream.read(buf)
                            if (read < 0) break
                            if (read == 0) continue
                            waitForSendQueue(viaP2p)
                            val chunk = if (read == buf.size) buf else buf.copyOf(read)
                            sendResponseFrame(
                                RelayCrypto.packHttpChunkFrame(
                                    RelayCrypto.FRAME_HTTP_RES_CHUNK,
                                    session.id,
                                    chunk,
                                ),
                            )
                        }
                    }
                }

                val endJson = JSONObject().put("id", session.id).toString()
                sendResponseFrame(
                    RelayCrypto.packFrame(
                        RelayCrypto.FRAME_HTTP_RES_END,
                        endJson.toByteArray(StandardCharsets.UTF_8),
                    ),
                )
            }
        } catch (e: Exception) {
            sendHttpError(session.id, e.message ?: "ローカル HTTP 転送に失敗しました")
        } finally {
            inboundHttpMap.remove(session.id)
        }
    }

    private fun sendHttpError(id: String, message: String) {
        val errJson = JSONObject()
            .put("id", id)
            .put("message", message)
            .toString()
        sendEncryptedFrame(
            RelayCrypto.packFrame(
                RelayCrypto.FRAME_HTTP_ERR,
                errJson.toByteArray(StandardCharsets.UTF_8),
            ),
        )
    }

    private fun headersToJson(headers: Headers): JSONObject = JSONObject().apply {
        for (i in 0 until headers.size) {
            val name = headers.name(i)
            if (name.lowercase() !in HOP_BY_HOP_HEADERS) {
                put(name.lowercase(), headers.value(i))
            }
        }
    }

    @Synchronized
    private fun getPinnedLocalClient(fingerprint: String): OkHttpClient {
        val normalized = Protocol.normalizeFingerprint(fingerprint)
        sharedLocalClientProvider?.let { return it(normalized) }
        val existing = cachedLocalClient
        if (existing != null && cachedLocalFingerprint == normalized) {
            return existing
        }
        val created = TlsHelper.createPinnedOkHttpClient(normalized) {
            connectTimeout(5, TimeUnit.SECONDS)
            readTimeout(60, TimeUnit.SECONDS)
            writeTimeout(60, TimeUnit.SECONDS)
        }
        cachedLocalFingerprint = normalized
        cachedLocalClient = created
        return created
    }
}
