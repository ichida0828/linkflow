package app.linkflow.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * PC 側サーバー（ポート 51820）へのペアリング、WebSocket 自動再接続、REST 送受信を担うクライアント。
 */
/** 再接続待機の上限（ミリ秒）。接続失敗が続いても 60 秒間隔まで間引く。 */
internal const val RECONNECT_BACKOFF_MAX_MS = 60_000L

/**
 * 接続失敗が続いたときの次の待機時間。1→2→4→8→15→30→60 秒（以降 60 秒固定）。
 * 成功時は呼び出し側で 1 秒に戻す。
 */
internal fun nextReconnectBackoffMs(currentMs: Long): Long = when {
    currentMs < 8_000L -> currentMs * 2
    currentMs < 15_000L -> 15_000L
    else -> (currentMs * 2).coerceAtMost(RECONNECT_BACKOFF_MAX_MS)
}

/** 中継接続中に発表モードの laser_move を合算する時間（ms）。P2P で直接つながっている間は合算しない */
private const val RELAY_LASER_MERGE_MS = 16L

/** 中継に回れるペアリングで、直接の接続を待つ時間（すぐ中継に回すため短くする） */
private const val DIRECT_PAIR_CONNECT_TIMEOUT_MS = 3_000L

/** ノックを受けたとき、直結の WebSocket の返事を待つ時間 */
private const val DIRECT_WS_PONG_TIMEOUT_MS = 3_000L

/**
 * 送信するデータを読んだ分だけ進み具合を知らせる入力。
 * 読むたびに [job] が取り消されていないか確かめ、取り消されていれば読むのをやめる（1 枚だけの送信中止に使う）。
 */
internal class ProgressInputStream(
    delegate: InputStream,
    private val total: Long,
    private val job: Job?,
    private val onProgress: ((sent: Long, total: Long) -> Unit)?,
) : FilterInputStream(delegate) {
    private var sent = 0L

    override fun read(): Int {
        job?.ensureActive()
        val value = super.read()
        if (value >= 0) advance(1L)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        job?.ensureActive()
        val n = super.read(b, off, len)
        if (n > 0) advance(n.toLong())
        return n
    }

    private fun advance(n: Long) {
        sent += n
        onProgress?.invoke(sent, total)
    }
}

/** 中継でのペアリング全体（接続待ち・やり取り）の上限 */
private const val RELAY_PAIR_TOTAL_TIMEOUT_MS = 20_000L

class PcClient(
    private val authStore: AuthStore,
    private val networkMonitor: NetworkMonitor,
    private val tlsIdentityProvider: () -> TlsHelper.DeviceTlsIdentity,
    private val onOpenUrlFromPc: (String) -> Unit = {},
    private val onClipboardTextFromPc: (text: String, hash: String, origin: String) -> Unit = { _, _, _ -> },
    private val onNotificationReplyFromPc: (key: String, text: String) -> Unit = { _, _ -> },
    private val onFindPhoneFromPc: (action: String) -> Unit = { _ -> },
    private val onPhoneScreenControlFromPc: (Protocol.PhoneScreenControl) -> Unit = { _ -> },
    private val onPhoneControlFromPc: (Protocol.PhoneControlCommand) -> Unit = { _ -> },
    private val onSeamlessCursorStateFromPc: (Protocol.SeamlessCursorState) -> Unit = { _ -> },
    private val onSeamlessCursorEventFromPc: (Protocol.SeamlessCursorEvent) -> Unit = { _ -> },
    private val onCameraScanRequestFromPc: (Protocol.CameraScanRequest) -> Unit = { _ -> },
    private val onWebSocketDisconnected: () -> Unit = {},
    private val batteryStatusProvider: () -> BatteryMonitor.BatteryStatus? = { null },
    private val localServerPortProvider: () -> Int = { 0 },
    private val portOverride: Int? = null,
    private val powerProfileProvider: () -> PowerProfile = { PowerProfile() },
    /** 中継へ接続するときに付ける利用資格ヘッダー（X-LinkFlow-Entitlement）の値。資格がなければ null */
    private val entitlementHeaderProvider: () -> String? = { null },
    /** 公式の中継か（テストで差し替える） */
    private val isOfficialRelay: (String) -> Boolean = AuthStore::isOfficialRelay,
    /** アクティブ PC が切り替わった（解除で変わった場合も含む）とき。PC 画面ミラーの切断などに使う */
    private val onActivePcChanged: () -> Unit = {},
    /** WebRTC P2P の実体を作る（null なら P2P は使わない）。中継につながったあとに、直接つなげるか試す */
    private val p2pHostFactory: ((P2pHostEvents) -> P2pHost)? = null,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    /** 中継・P2P の間に、次に LAN を試し直すまでの時間（引数は何回目か） */
    private val lanRetryIntervalProvider: (Int) -> Long = { attempt ->
        BatteryOptimizationPolicy.resolveLanRetryIntervalMs(powerProfileProvider(), attempt)
    },
    /** 発表モード中に、PC へ「発表中」を送り直す間隔 */
    private val presentationQuietResendMs: Long = 60_000L,
) {

    enum class ConnectionStatus(val displayLabel: String) {
        DISCONNECTED("未接続"),
        CONNECTING("接続中..."),
        CONNECTED("接続済み"),
    }

    data class ConnectionState(
        val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
        val transport: Protocol.TransportType = Protocol.TransportType.DISCONNECTED,
        val connectedHost: String? = null,
        val pcName: String? = null,
        val lastError: String? = null,
    )

    enum class Direction(val label: String) {
        OUTGOING("送信"),
        INCOMING("受信"),
    }

    data class TransferHistoryItem(
        val id: String = UUID.randomUUID().toString(),
        val direction: Direction,
        val kindLabel: String,
        val title: String,
        val detail: String,
        val success: Boolean,
        val timestampMillis: Long = System.currentTimeMillis(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _activePcId = MutableStateFlow(authStore.activePcId)

    /** いま接続する対象（アクティブ）の PC の pcId。PC の切り替え・解除で変わる */
    val activePcId: StateFlow<String?> = _activePcId.asStateFlow()

    /** 中継が 402（資格なし）を返したあと、この時刻まで中継へ再接続しない */
    @Volatile
    private var relayBlockedUntilMs: Long = 0L

    private val _history = MutableStateFlow<List<TransferHistoryItem>>(emptyList())
    val history: StateFlow<List<TransferHistoryItem>> = _history.asStateFlow()

    private val _lastRemoteInputError = MutableStateFlow<Pair<Long, String>?>(null)
    val lastRemoteInputError: StateFlow<Pair<Long, String>?> = _lastRemoteInputError.asStateFlow()

    private val asyncFallbackLock = Any()
    private var asyncFallbackInFlight = false
    private var pendingAsyncCommand: Protocol.RemoteInputCommand? = null

    private val relayMoveLock = Any()
    private var relayMoveAccumDx = 0
    private var relayMoveAccumDy = 0
    private var relayMoveFlushJob: Job? = null

    // 発表モードのレーザー移動（割合）を中継接続中に 16ms 窓で合算するための蓄積
    // （ポインターは遅れが目立つため、マウス移動の 40ms より短くする。1 人で使う範囲なら無料枠に余裕がある）
    private val relayLaserLock = Any()
    private var relayLaserAccumDx = 0f
    private var relayLaserAccumDy = 0f
    private var relayLaserFlushJob: Job? = null
    private var promoteJob: Job? = null
    private var lanRetryJob: Job? = null
    private var directCheckJob: Job? = null

    private val mdnsHosts = LinkedHashSet<String>()
    private val knockHosts = LinkedHashSet<String>()
    private val reconnectSignal = Channel<Unit>(Channel.CONFLATED)
    private val directPingWakeSignal = Channel<Unit>(Channel.CONFLATED)

    private var connectionLoopJob: Job? = null
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var lastDirectWsActivityMs: Long = 0L

    /** 直結の WebSocket で受け取ったメッセージの数（返事が来たかどうかの判定用） */
    private val directWsInboundCount = AtomicLong()

    @Volatile
    private var lastDirectDiscoveryAtMs: Long = 0L

    @Volatile
    private var pendingPromotedDirectHost: String? = null

    @Volatile
    private var activeRelayClient: RelayClient? = null

    @Volatile
    private var relayScreenFrameListener: ((ByteArray) -> Unit)? = null

    @Volatile
    private var relayDisconnectedListener: (() -> Unit)? = null

    /** P2P が開いた・閉じたときに呼ぶ（PC 画面ビューアが画質の表示を直すため） */
    @Volatile
    private var relayP2pListener: ((Boolean) -> Unit)? = null

    private var cachedClientFingerprint: String? = null
    private var cachedPinnedClient: OkHttpClient? = null

    private val sharedRelayHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var cachedLocalLoopbackFingerprint: String? = null

    @Volatile
    private var cachedLocalLoopbackClient: OkHttpClient? = null

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetMediaType = "application/octet-stream".toMediaType()
    private val pngMediaType = "image/png".toMediaType()

    /**
     * ペアリング URI から得た情報を使って PC の /api/pair を実行する。
     */
    suspend fun pair(
        payload: Protocol.PairingPayload,
        /** 直接がだめで、暗号化した中継に回る直前に呼ぶ（画面の表示用） */
        onRelayFallback: () -> Unit = {},
    ): Result<Protocol.PairResponse> =
        withContext(Dispatchers.IO) {
            val identity = tlsIdentityProvider()
            val canRelay = Protocol.canPairViaRelay(payload)
            val client = getPinnedClient(payload.certFingerprint).let { base ->
                // 中継に回れるなら、直接の接続待ちを短くして待たせない
                if (canRelay) {
                    base.newBuilder()
                        .connectTimeout(DIRECT_PAIR_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .build()
                } else {
                    base
                }
            }
            val requestBodyJson = Protocol.PairRequest(
                pairToken = payload.pairToken,
                deviceId = authStore.getOrCreateDeviceId(),
                deviceName = authStore.getDeviceName(),
                androidPort = Protocol.ANDROID_PORT,
                androidCertFingerprint = identity.fingerprint,
            ).toJson().toString()

            var lastError: Throwable? = null
            for (host in payload.hosts) {
                val url = "https://$host:${payload.port}/api/pair"
                val req = Request.Builder()
                    .url(url)
                    .post(requestBodyJson.toRequestBody(jsonMediaType))
                    .build()

                val outcome = runCatching {
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.code == 401) {
                            throw UnauthorizedPairException("ペアリングトークンが無効または期限切れです")
                        }
                        if (resp.code == 409) {
                            // 台数の上限など。PC が返す日本語の message をそのまま見せる
                            val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()
                                ?.takeIf { it.isNotBlank() }
                            throw PairRejectedException(msg ?: "この PC ではこれ以上ペアリングできません (409)")
                        }
                        if (!resp.isSuccessful) {
                            throw IOException("ペアリング失敗 (${resp.code})")
                        }
                        Protocol.PairResponse.fromJson(JSONObject(body)).also { requireSamePc(payload, it) }
                    }
                }

                if (outcome.isSuccess) {
                    val pairRes = outcome.getOrThrow()
                    val orderedHosts = buildList {
                        add(host)
                        payload.hosts.forEach { if (it !in this) add(it) }
                    }
                    authStore.savePairing(
                        pcId = pairRes.pcId,
                        pcName = pairRes.pcName,
                        authToken = pairRes.authToken,
                        pcCertFingerprint = payload.certFingerprint,
                        hosts = orderedHosts,
                        pcPort = payload.port,
                        relayUrl = pairRes.relayUrl ?: payload.relayUrl,
                    )
                    resetDiscoveryCaches()
                    _activePcId.value = authStore.activePcId
                    onActivePcChanged()
                    recordOutgoing(
                        kindLabel = "ペアリング",
                        title = pairRes.pcName,
                        detail = "$host とペアリングしました",
                        success = true,
                    )
                    reconnectNow()
                    return@withContext Result.success(pairRes)
                } else {
                    val err = outcome.exceptionOrNull()
                    if (err is UnauthorizedPairException || err is PairRejectedException) {
                        return@withContext Result.failure(err)
                    }
                    lastError = err
                }
            }

            // ここに来るのは、PC が「だめ」と答えずに、どのホストにも届かなかったとき
            if (Protocol.shouldTryRelayPairing(payload, directRejectedByPc = false)) {
                onRelayFallback()
                return@withContext pairViaRelay(payload, requestBodyJson)
            }

            // PC までは届いたが失敗した（500 など）ときは、その理由をそのまま見せる
            val reachedPc = lastError?.message?.startsWith("ペアリング失敗") == true
            Result.failure(
                if (reachedPc) lastError!!
                else IOException("PC に届きませんでした。同じ Wi-Fi につなぐか、PC の LinkFlow を最新にしてください。"),
            )
        }

    /** 返事の PC が QR の PC と違えば止める（ほかの PC の登録を上書きされないように） */
    private fun requireSamePc(payload: Protocol.PairingPayload, response: Protocol.PairResponse) {
        if (response.pcId != payload.pcId) {
            throw PairRejectedException("QR と違う PC から返事が来たため、ペアリングを中止しました")
        }
    }

    /**
     * 暗号化した中継経由でペアリングする（同じ Wi-Fi でないとき）。
     * 部屋と鍵は authToken の代わりに pairToken から作る。ペアリング用の接続は利用資格が要らない。
     */
    private suspend fun pairViaRelay(
        payload: Protocol.PairingPayload,
        requestBodyJson: String,
    ): Result<Protocol.PairResponse> {
        val relayUrl = payload.relayUrl ?: return Result.failure(IOException("中継サーバー URL がありません"))
        val relay = RelayClient(
            relayUrl = relayUrl,
            authToken = payload.pairToken,
            tlsIdentityProvider = tlsIdentityProvider,
            localPortProvider = localServerPortProvider,
            onWsJsonReceived = {},
            sharedRelayHttpClient = sharedRelayHttpClient,
            purpose = RelayClient.PURPOSE_PAIR,
        )
        // PC が対応していれば、返事に PC の署名を求める
        val proofKey = if (payload.pairProof) PairProof.generateKeyPair() else null
        val requestBody = proofKey?.let { PairProof.withKey(requestBodyJson, it) } ?: requestBodyJson
        val requestBytes = requestBody.toByteArray(Charsets.UTF_8)
        val outcome = runCatching {
            coroutineScope {
                val connection = launch { relay.connectAndWait() }
                try {
                    val connected = withTimeoutOrNull(RELAY_PAIR_TOTAL_TIMEOUT_MS) {
                        while (!relay.isPeerOnline()) {
                            if (connection.isCompleted) return@withTimeoutOrNull false
                            delay(100)
                        }
                        true
                    } ?: false
                    if (!connected) {
                        throw IOException("クラウド中継で PC に届きませんでした。PC の QR が期限切れ（5 分）になっていないか確かめて、PC で新しい QR を出してから読み取ってください。")
                    }
                    val resp = relay.sendHttpRequest(
                        method = "POST",
                        path = "/api/pair",
                        headers = mapOf("Content-Type" to "application/json"),
                        contentLength = requestBytes.size.toLong(),
                        bodyStreamProvider = { requestBytes.inputStream() },
                        timeoutMs = RELAY_PAIR_TOTAL_TIMEOUT_MS,
                    )
                    val body = String(resp.body, Charsets.UTF_8)
                    when {
                        resp.status == 401 ->
                            throw UnauthorizedPairException("ペアリングトークンが無効または期限切れです")
                        resp.status == 409 -> {
                            val msg = runCatching { JSONObject(body).optString("message") }.getOrNull()
                                ?.takeIf { it.isNotBlank() }
                            throw PairRejectedException(msg ?: "この PC ではこれ以上ペアリングできません (409)")
                        }
                        resp.status !in 200..299 -> throw IOException("ペアリング失敗 (${resp.status})")
                    }
                    val pairRes = if (proofKey != null) {
                        PairProof.open(body, requestBody, proofKey.private, payload.certFingerprint)
                    } else {
                        Protocol.PairResponse.fromJson(JSONObject(body))
                    }
                    requireSamePc(payload, pairRes)
                    pairRes
                } finally {
                    relay.close()
                    connection.cancel()
                }
            }
        }
        val pairRes = outcome.getOrElse { return Result.failure(it) }
        authStore.savePairing(
            pcId = pairRes.pcId,
            pcName = pairRes.pcName,
            authToken = pairRes.authToken,
            pcCertFingerprint = payload.certFingerprint,
            hosts = payload.hosts,
            pcPort = payload.port,
            relayUrl = pairRes.relayUrl ?: payload.relayUrl,
        )
        resetDiscoveryCaches()
        _activePcId.value = authStore.activePcId
        onActivePcChanged()
        recordOutgoing(
            kindLabel = "ペアリング",
            title = pairRes.pcName,
            detail = "クラウド中継でペアリングしました",
            success = true,
        )
        reconnectNow()
        return Result.success(pairRes)
    }

    fun start() {
        if (connectionLoopJob?.isActive == true) return
        connectionLoopJob = scope.launch {
            var backoffMs = 1_000L
            while (isActive) {
                if (!authStore.isPaired()) {
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        transport = Protocol.TransportType.DISCONNECTED,
                    )
                    withTimeoutOrNull(10_000L) { reconnectSignal.receive() }
                    continue
                }

                val candidates = collectCandidateHosts()
                val canUseRelay = authStore.relayEnabled &&
                    authStore.relayUrl.isNotBlank() &&
                    !authStore.authToken.isNullOrBlank() &&
                    !isRelayBlocked()
                if (candidates.isEmpty() && !canUseRelay) {
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        transport = Protocol.TransportType.DISCONNECTED,
                        pcName = authStore.pcName,
                        lastError = if (isRelayBlocked()) Entitlement.REQUIRED_MESSAGE else "接続先ホストが未登録です",
                    )
                    withTimeoutOrNull(5_000L) { reconnectSignal.receive() }
                    continue
                }

                _connectionState.value = _connectionState.value.copy(
                    status = ConnectionStatus.CONNECTING,
                    pcName = authStore.pcName,
                    lastError = null,
                )

                val networkSnapshot = networkMonitor.refresh()
                val promotedHost = pendingPromotedDirectHost.also { pendingPromotedDirectHost = null }
                val hasDirectDiscovery = promotedHost != null || hasRecentDirectDiscovery()
                val skipDirectLan = BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(
                    snapshot = networkSnapshot,
                    canUseRelay = canUseRelay,
                    hasDirectDiscovery = hasDirectDiscovery,
                )

                var connectedDuringPass = false
                if (!skipDirectLan) {
                    for (host in candidates) {
                        if (!isActive || !authStore.isPaired()) break
                        val succeeded = connectWebSocketAndWait(host)
                        if (succeeded) {
                            connectedDuringPass = true
                            backoffMs = 1_000L
                            break
                        }
                    }
                }

                if (!connectedDuringPass && isActive && authStore.isPaired() &&
                    authStore.relayEnabled && authStore.relayUrl.isNotBlank() && !isRelayBlocked()
                ) {
                    val relaySucceeded = connectRelayAndWait()
                    if (relaySucceeded) {
                        connectedDuringPass = true
                        backoffMs = 1_000L
                    }
                }

                if (!connectedDuringPass && isActive) {
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        transport = Protocol.TransportType.DISCONNECTED,
                        pcName = authStore.pcName,
                        lastError = if (isRelayBlocked()) {
                            Entitlement.REQUIRED_MESSAGE
                        } else {
                            "PC を探索中（LAN / テザリング / クラウド中継）"
                        },
                    )
                    withTimeoutOrNull(backoffMs) { reconnectSignal.receive() }
                    backoffMs = nextReconnectBackoffMs(backoffMs)
                }
            }
        }
    }

    fun stop() {
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        promoteJob?.cancel()
        promoteJob = null
        lanRetryJob?.cancel()
        lanRetryJob = null
        directCheckJob?.cancel()
        directCheckJob = null
        pendingPromotedDirectHost = null
        lastDirectDiscoveryAtMs = 0L
        relayMoveFlushJob?.cancel()
        relayMoveFlushJob = null
        synchronized(relayMoveLock) {
            relayMoveAccumDx = 0
            relayMoveAccumDy = 0
        }
        relayLaserFlushJob?.cancel()
        relayLaserFlushJob = null
        synchronized(relayLaserLock) {
            relayLaserAccumDx = 0f
            relayLaserAccumDy = 0f
        }
        activeWebSocket?.close(1000, "service_stopped")
        activeWebSocket = null
        activeRelayClient?.close()
        activeRelayClient = null
        onWebSocketDisconnected()
        _connectionState.value = ConnectionState(
            status = ConnectionStatus.DISCONNECTED,
            transport = Protocol.TransportType.DISCONNECTED,
            pcName = authStore.pcName,
        )
    }

    /** ペアリング済みの PC の一覧（登録順） */
    fun pairedPcs(): List<AuthStore.PairedPc> = authStore.getPairedPcs()

    /** 中継が 402 を返して再接続を止めている間は true */
    private fun isRelayBlocked(): Boolean = nowProvider() < relayBlockedUntilMs

    /** 無料コードの保存・購入状態の変化など、利用資格が変わったとき。中継の再接続の抑止を解いてつなぎ直す */
    fun onEntitlementChanged() {
        val wasBlocked = relayBlockedUntilMs != 0L
        relayBlockedUntilMs = 0L
        if (wasBlocked || _connectionState.value.status != ConnectionStatus.CONNECTED) {
            reconnectNow()
        }
    }

    /** PC を切り替えたときに、前の PC のために覚えていた探索結果と接続を捨てる */
    private fun resetDiscoveryCaches() {
        synchronized(mdnsHosts) { mdnsHosts.clear() }
        synchronized(knockHosts) { knockHosts.clear() }
        lastDirectDiscoveryAtMs = 0L
        pendingPromotedDirectHost = null
        relayBlockedUntilMs = 0L
        cachedClientFingerprint = null
        cachedPinnedClient = null
        _connectionState.value = ConnectionState(
            status = ConnectionStatus.DISCONNECTED,
            transport = Protocol.TransportType.DISCONNECTED,
            pcName = authStore.pcName,
        )
    }

    /**
     * 接続する PC を切り替える（同時につなぐのは選んだ 1 台だけ）。
     * いまの接続は切り、選んだ PC へつなぎ直す。登録のない pcId なら false。
     */
    fun switchActivePc(pcId: String): Boolean {
        if (authStore.activePcId == pcId) return true
        if (!authStore.setActivePc(pcId)) return false
        resetDiscoveryCaches()
        _activePcId.value = authStore.activePcId
        onActivePcChanged()
        reconnectNow()
        return true
    }

    /** 1 台だけペアリングを解除する。アクティブ PC だったときは残りの PC（先頭）へ切り替わる */
    fun removePairedPc(pcId: String) {
        val wasActive = authStore.activePcId == pcId
        authStore.removePc(pcId)
        if (wasActive) {
            resetDiscoveryCaches()
            _activePcId.value = authStore.activePcId
            onActivePcChanged()
            reconnectNow()
        }
    }

    /** すべての PC のペアリングを解除する */
    fun removeAllPairedPcs() {
        authStore.clearPairing()
        resetDiscoveryCaches()
        _activePcId.value = authStore.activePcId
        onActivePcChanged()
        reconnectNow()
    }

    fun reconnectNow() {
        activeWebSocket?.cancel()
        activeRelayClient?.close()
        activeRelayClient = null
        reconnectSignal.trySend(Unit)
    }

    fun onPowerProfileChanged() {
        directPingWakeSignal.trySend(Unit)
        activeRelayClient?.let { relay ->
            relay.notifyPowerProfileChanged()
            // 画面を点けたら、長くしていた間隔を待たずに LAN を試し直す
            if (powerProfileProvider().isInteractive && relay.isPeerOnline()) startLanRetry(relay)
        }
    }

    fun onRelaySettingsChanged() {
        val usingRelay = activeRelayClient != null ||
            _connectionState.value.transport.viaRelayTunnel
        if (usingRelay || _connectionState.value.status != ConnectionStatus.CONNECTED) {
            activeRelayClient?.close()
            activeRelayClient = null
            reconnectSignal.trySend(Unit)
        }
    }

    /** 中継のトンネル経由（P2P で直接つながっている間も含む）で PC と話せているか */
    fun isRelayConnected(): Boolean {
        val state = _connectionState.value
        return state.status == ConnectionStatus.CONNECTED &&
            state.transport.viaRelayTunnel &&
            activeRelayClient?.isPeerOnline() == true
    }

    /** 中継の相手と WebRTC P2P で直接つながっているか（PC 画面の高画質を選べる） */
    fun isP2pActive(): Boolean =
        isRelayConnected() && activeRelayClient?.isP2pOpen() == true

    fun sendRelayScreenControl(action: String, quality: String = Protocol.SCREEN_QUALITY_LOW): Boolean =
        activeRelayClient?.sendScreenControl(action, quality) == true

    fun setRelayScreenListeners(
        onFrame: ((ByteArray) -> Unit)?,
        onDisconnected: (() -> Unit)?,
        onP2pChanged: ((Boolean) -> Unit)? = null,
    ) {
        relayScreenFrameListener = onFrame
        relayDisconnectedListener = onDisconnected
        relayP2pListener = onP2pChanged
    }

    fun onNetworkChanged() {
        notifyNetworkStatus()
        val state = _connectionState.value
        if (activeRelayClient != null || state.transport.viaRelayTunnel) {
            tryPromoteDirectFromRelay()
        } else if (state.status != ConnectionStatus.CONNECTED) {
            reconnectNow()
        } else {
            verifyDirectConnection()
        }
    }

    /**
     * 直結中にネットワークが変わったとき、PC へまだ届くかを確かめ、届かなければ直結を切る。
     * 切れた TCP は OS があきらめるまで数十秒気づけないので、待たずに中継へ移るため。
     */
    private fun verifyDirectConnection() {
        val webSocket = activeWebSocket ?: return
        val host = _connectionState.value.connectedHost ?: return
        val fingerprint = authStore.pcCertFingerprint ?: return
        directCheckJob?.cancel()
        directCheckJob = scope.launch {
            val startedAtMs = System.currentTimeMillis()
            val port = portOverride ?: authStore.pcPort
            // 変わる前の回線の接続を使い回さないよう、専用の接続プールで確かめる
            val probeClient = getPinnedClient(fingerprint).newBuilder()
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .callTimeout(3, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url("https://$host:$port/api/health").get().build()
            // Wi-Fi・テザリングが残っているときは、切り替わりの途中かもしれないので 2 回確かめる
            val attempts = if (networkMonitor.refresh().hasLocalDirectInterface) 2 else 1
            repeat(attempts) { attempt ->
                if (attempt > 0) delay(500L)
                val reachable = runCatching {
                    probeClient.newCall(request).execute().use { true }
                }.getOrDefault(false)
                if (reachable) return@launch
            }
            if (!isActive || activeWebSocket !== webSocket) return@launch
            // 届かないと分かった直結先を、つなぎ直すときに先に試して待たされないようにする
            if (lastDirectDiscoveryAtMs <= startedAtMs) lastDirectDiscoveryAtMs = 0L
            webSocket.cancel()
        }
    }

    /**
     * 直結の WebSocket に ping を送り、返事がなければつなぎ直す。
     * スリープ中に PC 側だけが接続を閉じると、スマートフォンはしばらく気づけないため、ノックを受けたときに確かめる。
     */
    private fun reconnectIfDirectSocketIsDead() {
        val webSocket = activeWebSocket ?: return
        directCheckJob?.cancel()
        directCheckJob = scope.launch {
            val before = directWsInboundCount.get()
            val nowMs = System.currentTimeMillis()
            val intervalMs = BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(powerProfileProvider())
            val answered = webSocket.send(Protocol.buildPingJson(nowMs, intervalMs)) &&
                withTimeoutOrNull(DIRECT_WS_PONG_TIMEOUT_MS) {
                    while (directWsInboundCount.get() == before) delay(50L)
                    true
                } == true
            if (!answered && isActive && activeWebSocket === webSocket) reconnectNow()
        }
    }

    fun onMdnsHostFound(host: String, port: Int, pcId: String?) {
        val expectedPcId = authStore.pcId
        val trimmed = host.trim()
        if (!expectedPcId.isNullOrEmpty() && !pcId.isNullOrEmpty() && pcId != expectedPcId) {
            // 非アクティブ PC: ホスト情報の更新だけ行い、接続先は奪わない
            updateInactivePcHosts(pcId, listOf(trimmed), port)
            return
        }
        if (trimmed.isEmpty()) return
        synchronized(mdnsHosts) {
            mdnsHosts.remove(trimmed)
            mdnsHosts.add(trimmed)
        }
        lastDirectDiscoveryAtMs = System.currentTimeMillis()
        if (port in 1..65535 && portOverride == null) {
            authStore.pcPort = port
        }
        authStore.addOrPromoteHost(trimmed)
        val state = _connectionState.value
        if (activeRelayClient != null || state.transport.viaRelayTunnel) {
            tryPromoteDirectFromRelay(listOf(trimmed))
        } else if (state.status != ConnectionStatus.CONNECTED) {
            reconnectNow()
        }
    }

    /** 非アクティブ PC のホスト・ポートの記録だけを更新する（接続は変えない） */
    private fun updateInactivePcHosts(pcId: String, hosts: List<String>, port: Int) {
        if (authStore.getPairedPcs().none { it.pcId == pcId }) return
        hosts.map { it.trim() }.filter { it.isNotEmpty() }.reversed().forEach { authStore.addOrPromoteHostFor(pcId, it) }
        if (port in 1..65535 && portOverride == null) {
            authStore.setPcPortFor(pcId, port)
        }
    }

    /**
     * PC からの knock。fromPcId は knock を送ってきた PC（トークンから特定）。
     * アクティブ以外の PC からの knock はホスト情報の更新だけにして、接続先を奪わない。
     */
    fun onKnockReceived(hosts: List<String>, port: Int, remoteIp: String?, fromPcId: String? = null) {
        val activeId = authStore.activePcId
        if (fromPcId != null && activeId != null && fromPcId != activeId) {
            updateInactivePcHosts(fromPcId, listOfNotNull(remoteIp) + hosts, port)
            return
        }
        val discovered = buildList {
            synchronized(knockHosts) {
                if (!remoteIp.isNullOrBlank()) {
                    knockHosts.remove(remoteIp)
                    knockHosts.add(remoteIp)
                    authStore.addOrPromoteHost(remoteIp)
                    add(remoteIp)
                }
                hosts.forEach { h ->
                    val trimmed = h.trim()
                    if (trimmed.isNotEmpty()) {
                        knockHosts.remove(trimmed)
                        knockHosts.add(trimmed)
                        authStore.addOrPromoteHost(trimmed)
                        add(trimmed)
                    }
                }
            }
        }
        if (discovered.isNotEmpty()) {
            lastDirectDiscoveryAtMs = System.currentTimeMillis()
        }
        if (port in 1..65535 && portOverride == null) {
            authStore.pcPort = port
        }
        if (activeRelayClient != null || _connectionState.value.transport.viaRelayTunnel) {
            tryPromoteDirectFromRelay(discovered)
        } else if (activeWebSocket != null && _connectionState.value.status == ConnectionStatus.CONNECTED) {
            // PC は直結中も定期的にノックしてくる。生きている接続は切らず、返事がないときだけつなぎ直す
            reconnectIfDirectSocketIsDead()
        } else {
            reconnectNow()
        }
    }

    fun notifyNetworkStatus() {
        val isRelay = isRelayConnected()
        if (activeWebSocket == null && !isRelay) return
        val snapshot = networkMonitor.refresh()
        val transport = NetworkMonitor.resolveTransport(
            connectedHost = _connectionState.value.connectedHost,
            snapshot = snapshot,
            isRelay = isRelay,
            isP2p = isRelay && activeRelayClient?.isP2pOpen() == true,
        )
        _connectionState.value = _connectionState.value.copy(transport = transport)
        val msg = Protocol.buildNetworkStatusJson(
            transport = transport,
            isMetered = authStore.effectiveMeteredForPc(snapshot.isMetered),
            lanIps = if (isRelay) snapshot.directIps else emptyList(),
        )
        sendWsText(msg)
    }

    fun notifyPhotoAdded(item: Protocol.PhotoItem) {
        sendWsText(Protocol.buildPhotoAddedJson(item))
    }

    private fun sendWsText(json: String): Boolean {
        val ws = activeWebSocket
        if (ws != null) {
            return ws.send(json).also { sent ->
                if (sent) {
                    lastDirectWsActivityMs = System.currentTimeMillis()
                }
            }
        }
        if (isRelayConnected()) {
            return activeRelayClient?.sendWsJson(json) == true
        }
        return false
    }

    /**
     * クリップボードテキストを PC へ送信する（WS 優先、未接続時は REST /api/clipboard へフォールバック）。
     */
    suspend fun sendClipboardText(
        text: String,
        hash: String = Protocol.sha256Hex(text),
    ): Result<String> {
        val msg = Protocol.buildClipboardSyncJson(
            text = text,
            hash = hash,
            origin = Protocol.ORIGIN_ANDROID,
        )
        if (sendWsText(msg)) {
            recordOutgoing(
                kindLabel = "クリップボード",
                title = text.take(60),
                detail = "PC へテキストを同期しました (WS)",
                success = true,
            )
            return Result.success(hash)
        }

        val restPayload = Protocol.ClipboardSyncRequest(
            kind = Protocol.CLIPBOARD_KIND_TEXT,
            text = text,
            hash = hash,
            origin = Protocol.ORIGIN_ANDROID,
        ).toJson().toString()

        return postJsonToPc("/api/clipboard", restPayload).map { body ->
            val res = runCatching { Protocol.ClipboardSyncResponse.fromJson(JSONObject(body)) }.getOrNull()
            val resolvedHash = res?.hash?.takeIf { it.isNotEmpty() } ?: hash
            recordOutgoing(
                kindLabel = "クリップボード",
                title = text.take(60),
                detail = "PC へテキストを同期しました (REST)",
                success = true,
            )
            resolvedHash
        }
    }

    /**
     * クリップボード PNG 画像を PC の /api/clipboard へ送信する。
     */
    suspend fun sendClipboardImage(
        pngBytes: ByteArray,
        hash: String = Protocol.sha256Hex(pngBytes),
    ): Result<String> = withContext(Dispatchers.IO) {
        if (pngBytes.size > Protocol.MAX_CLIPBOARD_IMAGE_BYTES) {
            return@withContext Result.failure(IllegalArgumentException("画像サイズが上限 (8MB) を超えています"))
        }
        val token = authStore.authToken
            ?: return@withContext Result.failure(IllegalStateException("PC とペアリングされていません"))
        val fingerprint = authStore.pcCertFingerprint
            ?: return@withContext Result.failure(IllegalStateException("PC の証明書情報がありません"))

        val relay = activeRelayClient
        if (activeWebSocket == null && relay != null && isRelayConnected()) {
            return@withContext sendHttpViaRelay(
                relay = relay,
                method = "POST",
                path = "/api/clipboard",
                headers = mapOf(
                    "Authorization" to "Bearer $token",
                    "Content-Type" to "image/png",
                    "X-Clipboard-Hash" to hash,
                    "X-Clipboard-Origin" to Protocol.ORIGIN_ANDROID,
                ),
                contentLength = pngBytes.size.toLong(),
                bodyStreamProvider = { ByteArrayInputStream(pngBytes) },
                failurePrefix = "クリップボード画像送信失敗",
            ).map { body ->
                val resolvedHash = Protocol.ClipboardSyncResponse.fromJson(JSONObject(body)).hash.ifEmpty { hash }
                recordOutgoing(
                    kindLabel = "クリップボード",
                    title = "画像 (${pngBytes.size / 1024} KB)",
                    detail = "PC（クラウド中継）へ画像を同期しました",
                    success = true,
                )
                resolvedHash
            }
        }

        val hosts = collectCandidateHosts()
        if (hosts.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("接続先 PC のアドレスが不明です"))
        }

        val client = getPinnedClient(fingerprint)
        val port = portOverride ?: authStore.pcPort
        var lastError: Throwable? = null
        for (host in hosts) {
            val req = Request.Builder()
                .url("https://$host:$port/api/clipboard")
                .header("Authorization", "Bearer $token")
                .header("X-Clipboard-Hash", hash)
                .header("X-Clipboard-Origin", Protocol.ORIGIN_ANDROID)
                .post(pngBytes.toRequestBody(pngMediaType))
                .build()

            val attempt = runCatching {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 401) throw UnauthorizedPairException("認証エラー (401)")
                    if (!resp.isSuccessful) throw IOException("クリップボード画像送信失敗 (${resp.code})")
                    Protocol.ClipboardSyncResponse.fromJson(JSONObject(body)).hash.ifEmpty { hash }
                }
            }

            if (attempt.isSuccess) {
                authStore.addOrPromoteHost(host)
                val resolvedHash = attempt.getOrThrow()
                recordOutgoing(
                    kindLabel = "クリップボード",
                    title = "画像 (${pngBytes.size / 1024} KB)",
                    detail = "PC ($host) へ画像を同期しました",
                    success = true,
                )
                return@withContext Result.success(resolvedHash)
            } else {
                lastError = attempt.exceptionOrNull()
                if (lastError is UnauthorizedPairException) break
            }
        }

        Result.failure(lastError ?: IOException("PC への画像送信に失敗しました"))
    }

    fun sendNotificationPosted(
        key: String,
        packageName: String,
        appName: String,
        title: String,
        text: String,
        otpCode: String?,
        canReply: Boolean,
        postedAt: Long,
    ): Boolean {
        val json = Protocol.buildNotificationPostedJson(
            key = key,
            packageName = packageName,
            appName = appName,
            title = title,
            text = text,
            otpCode = otpCode,
            canReply = canReply,
            postedAt = postedAt,
        )
        return sendWsText(json)
    }

    fun sendNotificationRemoved(key: String): Boolean =
        sendWsText(Protocol.buildNotificationRemovedJson(key))

    fun sendDeviceStatus(batteryLevel: Int, isCharging: Boolean): Boolean {
        if (batteryLevel !in 0..100) return false
        return sendWsText(Protocol.buildDeviceStatusJson(batteryLevel = batteryLevel, isCharging = isCharging))
    }

    /** 発表モード中（PC の通知を止めている）か。つなぎ直したときに PC へ伝え直す */
    @Volatile
    private var presentationQuiet = false
    private var presentationQuietJob: Job? = null
    private val presentationQuietLock = Any()

    /**
     * 発表モードの開始・終了を PC へ知らせる。PC は最後の知らせから 3 分で通知を元に戻すので、
     * 発表中は 1 分ごとに送り直す（アプリが落ちても PC の通知が止まったままにならない）。
     */
    fun setPresentationQuiet(active: Boolean) {
        synchronized(presentationQuietLock) {
            if (presentationQuiet == active) return
            presentationQuiet = active
            presentationQuietJob?.cancel()
            presentationQuietJob = scope.launch {
                do {
                    // 開始と終了が続いても古い状態が後から届かないよう、送る瞬間の状態を順番に送る
                    synchronized(presentationQuietLock) {
                        sendWsText(Protocol.buildPresentationStateJson(presentationQuiet))
                    }
                    delay(presentationQuietResendMs)
                } while (presentationQuiet)
            }
        }
    }

    fun getCandidateHosts(): List<String> = collectCandidateHosts()

    /**
     * リモコン入力を PC へ送信する（WS 優先、未接続時は REST /api/remote-input へフォールバック）。
     */
    suspend fun sendRemoteInput(command: Protocol.RemoteInputCommand): Result<Unit> {
        if (sendWsText(Protocol.buildRemoteInputJson(command))) {
            return Result.success(Unit)
        }
        val payload = command.toJson(includeType = true).toString()
        return postJsonToPc("/api/remote-input", payload).map { Unit }
    }

    /**
     * 高頻度リモコン入力（マウス移動・スクロール等）を UI をブロックせず非同期送信する。
     * リレー接続中の mouse_move は無料枠節約のため 40ms 窓で dx/dy を合算する（laser_move は 16ms 窓、P2P の間は合算しない）。
     * WS 未接続時の REST フォールバックは同時 1 リクエストに制限し、待機中の移動・スクロールを合算する。
     */
    fun sendRemoteInputAsync(command: Protocol.RemoteInputCommand) {
        val ws = activeWebSocket
        if (ws != null && ws.send(Protocol.buildRemoteInputJson(command))) {
            return
        }
        val relay = activeRelayClient
        if (relay != null && isRelayConnected()) {
            if (command is Protocol.RemoteInputCommand.MouseMove) {
                synchronized(relayMoveLock) {
                    relayMoveAccumDx += command.dx
                    relayMoveAccumDy += command.dy
                    if (relayMoveFlushJob?.isActive != true) {
                        relayMoveFlushJob = scope.launch {
                            delay(40L)
                            flushRelayMouseMoveLocked()
                        }
                    }
                }
            } else if (command is Protocol.RemoteInputCommand.LaserMove && !relay.isP2pOpen()) {
                synchronized(relayLaserLock) {
                    relayLaserAccumDx = (relayLaserAccumDx + command.dx).coerceIn(-1f, 1f)
                    relayLaserAccumDy = (relayLaserAccumDy + command.dy).coerceIn(-1f, 1f)
                    if (relayLaserFlushJob?.isActive != true) {
                        relayLaserFlushJob = scope.launch {
                            delay(RELAY_LASER_MERGE_MS)
                            flushRelayLaserMoveLocked()
                        }
                    }
                }
            } else {
                flushRelayMouseMoveLocked()
                // laser_stop など他の操作（P2P に切り替わった直後の移動も含む）の前に、溜まったレーザー移動を先に送って順序を保つ
                flushRelayLaserMoveLocked()
                relay.sendWsJson(Protocol.buildRemoteInputJson(command))
            }
            return
        }
        val shouldStartWorker: Boolean
        synchronized(asyncFallbackLock) {
            val prev = pendingAsyncCommand
            pendingAsyncCommand = when {
                prev is Protocol.RemoteInputCommand.MouseMove &&
                    command is Protocol.RemoteInputCommand.MouseMove ->
                    Protocol.RemoteInputCommand.MouseMove(
                        dx = prev.dx + command.dx,
                        dy = prev.dy + command.dy,
                    )
                prev is Protocol.RemoteInputCommand.MouseScroll &&
                    command is Protocol.RemoteInputCommand.MouseScroll ->
                    Protocol.RemoteInputCommand.MouseScroll(
                        dx = prev.dx + command.dx,
                        dy = prev.dy + command.dy,
                    )
                prev is Protocol.RemoteInputCommand.LaserMove &&
                    command is Protocol.RemoteInputCommand.LaserMove ->
                    Protocol.RemoteInputCommand.LaserMove(
                        dx = (prev.dx + command.dx).coerceIn(-1f, 1f),
                        dy = (prev.dy + command.dy).coerceIn(-1f, 1f),
                    )
                else -> command
            }
            if (asyncFallbackInFlight) {
                shouldStartWorker = false
            } else {
                asyncFallbackInFlight = true
                shouldStartWorker = true
            }
        }
        if (!shouldStartWorker) return

        scope.launch {
            while (true) {
                val next = synchronized(asyncFallbackLock) {
                    val item = pendingAsyncCommand
                    pendingAsyncCommand = null
                    if (item == null) {
                        asyncFallbackInFlight = false
                    }
                    item
                } ?: break
                sendRemoteInput(next)
            }
        }
    }

    private suspend fun postJsonToPc(path: String, jsonPayload: String): Result<String> =
        withContext(Dispatchers.IO) {
            val token = authStore.authToken
                ?: return@withContext Result.failure(IllegalStateException("PC とペアリングされていません"))
            val fingerprint = authStore.pcCertFingerprint
                ?: return@withContext Result.failure(IllegalStateException("PC の証明書情報がありません"))

            val relay = activeRelayClient
            if (activeWebSocket == null && relay != null && isRelayConnected()) {
                val payloadBytes = jsonPayload.toByteArray(StandardCharsets.UTF_8)
                return@withContext sendHttpViaRelay(
                    relay = relay,
                    method = "POST",
                    path = path,
                    headers = mapOf(
                        "Authorization" to "Bearer $token",
                        "Content-Type" to "application/json; charset=utf-8",
                    ),
                    contentLength = payloadBytes.size.toLong(),
                    bodyStreamProvider = { ByteArrayInputStream(payloadBytes) },
                    failurePrefix = "送信失敗",
                )
            }

            val hosts = collectCandidateHosts()
            if (hosts.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("接続先 PC のアドレスが不明です"))
            }

            val client = getPinnedClient(fingerprint)
            val port = portOverride ?: authStore.pcPort
            var lastError: Throwable? = null
            for (host in hosts) {
                val req = Request.Builder()
                    .url("https://$host:$port$path")
                    .header("Authorization", "Bearer $token")
                    .post(jsonPayload.toRequestBody(jsonMediaType))
                    .build()

                val attempt = runCatching {
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.code == 401) throw UnauthorizedPairException("認証エラー (401)")
                        if (!resp.isSuccessful) throw IOException("送信失敗 (${resp.code})")
                        body
                    }
                }

                if (attempt.isSuccess) {
                    authStore.addOrPromoteHost(host)
                    return@withContext attempt
                } else {
                    lastError = attempt.exceptionOrNull()
                    if (lastError is UnauthorizedPairException) break
                }
            }
            Result.failure(lastError ?: IOException("PC との通信に失敗しました"))
        }

    /**
     * ファイル・写真・APK を PC の /api/upload へ送信する。
     */
    suspend fun uploadToPc(
        transferId: String = UUID.randomUUID().toString(),
        fileName: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        size: Long,
        scanRequestId: String? = null,
        /** 送った分の進み具合（送った量, 全体の量）。全体が分からないときは total が -1 */
        onProgress: ((sent: Long, total: Long) -> Unit)? = null,
        streamProvider: () -> InputStream?,
    ): Result<Protocol.UploadResponse> = withContext(Dispatchers.IO) {
        TransferActivity.track { uploadToPcInternal(transferId, fileName, mimeType, kind, size, scanRequestId, onProgress, streamProvider) }
    }

    private suspend fun uploadToPcInternal(
        transferId: String,
        fileName: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        size: Long,
        scanRequestId: String?,
        onProgress: ((sent: Long, total: Long) -> Unit)?,
        streamProvider: () -> InputStream?,
    ): Result<Protocol.UploadResponse> = withContext(Dispatchers.IO) {
        // 呼び出し側の Job を取り消すと、通信中の送信も止まる（写真 1 枚だけの中止に使う）
        val uploadJob = coroutineContext[Job]
        val trackedStreamProvider: () -> InputStream? = {
            streamProvider()?.let { ProgressInputStream(it, size, uploadJob, onProgress) }
        }
        val token = authStore.authToken
            ?: return@withContext Result.failure(IllegalStateException("PC とペアリングされていません"))
        val fingerprint = authStore.pcCertFingerprint
            ?: return@withContext Result.failure(IllegalStateException("PC の証明書情報がありません"))

        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
        val normalizedScanRequestId = scanRequestId?.trim()?.takeIf { it.isNotEmpty() }

        val relay = activeRelayClient
        if (activeWebSocket == null && relay != null && isRelayConnected()) {
            val headers = buildMap {
                put("Authorization", "Bearer $token")
                put("Content-Type", "application/octet-stream")
                put("X-Transfer-Id", transferId)
                put("X-File-Name", encodedName)
                put("X-Mime-Type", mimeType.ifBlank { "application/octet-stream" })
                put("X-Transfer-Kind", kind.wireValue)
                if (size >= 0L) put("X-File-Size", size.toString())
                if (normalizedScanRequestId != null) {
                    put(Protocol.HEADER_SCAN_REQUEST_ID, normalizedScanRequestId)
                }
            }
            val res = sendHttpViaRelay(
                relay = relay,
                method = "POST",
                path = "/api/upload",
                headers = headers,
                contentLength = size,
                bodyStreamProvider = trackedStreamProvider,
                failurePrefix = "送信失敗",
            ).mapCatching { body ->
                Protocol.UploadResponse.fromJson(JSONObject(body))
            }
            // 取り消されたときは失敗として記録せず、そのまま中断する
            coroutineContext.ensureActive()
            if (res.isSuccess) {
                recordOutgoing(
                    kindLabel = kind.displayLabel,
                    title = fileName,
                    detail = "PC（クラウド中継）へ送信完了",
                    success = true,
                )
            } else {
                recordOutgoing(
                    kindLabel = kind.displayLabel,
                    title = fileName,
                    detail = res.exceptionOrNull()?.message ?: "送信失敗",
                    success = false,
                )
            }
            return@withContext res
        }

        val hosts = collectCandidateHosts()
        if (hosts.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("接続先 PC のアドレスが不明です"))
        }

        val client = getPinnedClient(fingerprint)
        val port = portOverride ?: authStore.pcPort

        var lastError: Throwable? = null
        for (host in hosts) {
            val requestBody = object : RequestBody() {
                override fun contentType() = octetMediaType
                override fun contentLength(): Long = if (size >= 0L) size else -1L
                override fun writeTo(sink: BufferedSink) {
                    val input = trackedStreamProvider()
                        ?: throw IOException("送信ファイルのストリームを開けませんでした")
                    input.use { stream ->
                        sink.writeAll(stream.source())
                    }
                }
            }

            val req = Request.Builder()
                .url("https://$host:$port/api/upload")
                .header("Authorization", "Bearer $token")
                .header("X-Transfer-Id", transferId)
                .header("X-File-Name", encodedName)
                .header("X-Mime-Type", mimeType.ifBlank { "application/octet-stream" })
                .header("X-Transfer-Kind", kind.wireValue)
                .apply {
                    if (size >= 0L) header("X-File-Size", size.toString())
                    if (normalizedScanRequestId != null) {
                        header(Protocol.HEADER_SCAN_REQUEST_ID, normalizedScanRequestId)
                    }
                }
                .post(requestBody)
                .build()

            val call = client.newCall(req)
            @OptIn(InternalCoroutinesApi::class)
            val cancelHandle = uploadJob?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) call.cancel()
            }
            val attempt = runCatching {
                call.execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 401) {
                        throw UnauthorizedPairException("認証エラー (401)")
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("送信失敗 (${resp.code})")
                    }
                    Protocol.UploadResponse.fromJson(JSONObject(body))
                }
            }
            cancelHandle?.dispose()
            // 取り消されたときは失敗として記録せず、そのまま中断する
            coroutineContext.ensureActive()

            if (attempt.isSuccess) {
                val res = attempt.getOrThrow()
                authStore.addOrPromoteHost(host)
                recordOutgoing(
                    kindLabel = kind.displayLabel,
                    title = fileName,
                    detail = "PC ($host) へ送信完了",
                    success = true,
                )
                return@withContext Result.success(res)
            } else {
                lastError = attempt.exceptionOrNull()
                if (lastError is UnauthorizedPairException) break
            }
        }

        recordOutgoing(
            kindLabel = kind.displayLabel,
            title = fileName,
            detail = lastError?.message ?: "送信失敗",
            success = false,
        )
        Result.failure(lastError ?: IOException("PC へのファイル送信に失敗しました"))
    }

    /**
     * メモリ上のバイト列（スキャン画像や単一ページ PDF 等）を PC の /api/upload へ送信する。
     */
    suspend fun uploadBytes(
        bytes: ByteArray,
        fileName: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        transferId: String = UUID.randomUUID().toString(),
        scanRequestId: String? = null,
    ): Result<Protocol.UploadResponse> = uploadToPc(
        transferId = transferId,
        fileName = fileName,
        mimeType = mimeType,
        kind = kind,
        size = bytes.size.toLong(),
        scanRequestId = scanRequestId,
        streamProvider = { ByteArrayInputStream(bytes) },
    )

    /**
     * URL を PC の /api/open-url へ送信して PC 側ブラウザで開く。
     */
    suspend fun sendUrlToPc(rawUrl: String): Result<Protocol.OpenUrlResponse> =
        withContext(Dispatchers.IO) {
            val normalizedUrl = Protocol.normalizeHttpUrl(rawUrl)
                ?: return@withContext Result.failure(
                    IllegalArgumentException("http:// または https:// で始まる有効な URL を入力してください"),
                )
            val token = authStore.authToken
                ?: return@withContext Result.failure(IllegalStateException("PC とペアリングされていません"))
            val fingerprint = authStore.pcCertFingerprint
                ?: return@withContext Result.failure(IllegalStateException("PC の証明書情報がありません"))
            val payload = JSONObject().put("url", normalizedUrl).toString()

            val relay = activeRelayClient
            if (activeWebSocket == null && relay != null && isRelayConnected()) {
                val payloadBytes = payload.toByteArray(StandardCharsets.UTF_8)
                val res = sendHttpViaRelay(
                    relay = relay,
                    method = "POST",
                    path = "/api/open-url",
                    headers = mapOf(
                        "Authorization" to "Bearer $token",
                        "Content-Type" to "application/json; charset=utf-8",
                    ),
                    contentLength = payloadBytes.size.toLong(),
                    bodyStreamProvider = { ByteArrayInputStream(payloadBytes) },
                    failurePrefix = "URL 送信失敗",
                ).mapCatching { body ->
                    Protocol.OpenUrlResponse.fromJson(JSONObject(body))
                }
                if (res.isSuccess) {
                    recordOutgoing(
                        kindLabel = "URL",
                        title = normalizedUrl,
                        detail = "PC（クラウド中継）で開きました",
                        success = true,
                    )
                } else {
                    recordOutgoing(
                        kindLabel = "URL",
                        title = normalizedUrl,
                        detail = res.exceptionOrNull()?.message ?: "送信失敗",
                        success = false,
                    )
                }
                return@withContext res
            }

            val hosts = collectCandidateHosts()
            if (hosts.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("接続先 PC のアドレスが不明です"))
            }

            val client = getPinnedClient(fingerprint)
            val port = portOverride ?: authStore.pcPort

            var lastError: Throwable? = null
            for (host in hosts) {
                val req = Request.Builder()
                    .url("https://$host:$port/api/open-url")
                    .header("Authorization", "Bearer $token")
                    .post(payload.toRequestBody(jsonMediaType))
                    .build()

                val attempt = runCatching {
                    client.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.code == 401) throw UnauthorizedPairException("認証エラー (401)")
                        if (!resp.isSuccessful) throw IOException("URL 送信失敗 (${resp.code})")
                        Protocol.OpenUrlResponse.fromJson(JSONObject(body))
                    }
                }

                if (attempt.isSuccess) {
                    val res = attempt.getOrThrow()
                    authStore.addOrPromoteHost(host)
                    recordOutgoing(
                        kindLabel = "URL",
                        title = normalizedUrl,
                        detail = "PC ($host) で開きました",
                        success = true,
                    )
                    return@withContext Result.success(res)
                } else {
                    lastError = attempt.exceptionOrNull()
                    if (lastError is UnauthorizedPairException) break
                }
            }

            recordOutgoing(
                kindLabel = "URL",
                title = normalizedUrl,
                detail = lastError?.message ?: "送信失敗",
                success = false,
            )
            Result.failure(lastError ?: IOException("PC への URL 送信に失敗しました"))
        }

    fun recordIncomingHistory(kindLabel: String, title: String, detail: String, success: Boolean = true) {
        recordHistory(
            direction = Direction.INCOMING,
            kindLabel = kindLabel,
            title = title,
            detail = detail,
            success = success,
        )
    }

    private fun recordOutgoing(kindLabel: String, title: String, detail: String, success: Boolean) =
        recordHistory(Direction.OUTGOING, kindLabel, title, detail, success)

    private fun recordHistory(
        direction: Direction,
        kindLabel: String,
        title: String,
        detail: String,
        success: Boolean,
    ) {
        val entry = TransferHistoryItem(
            direction = direction,
            kindLabel = kindLabel,
            title = title,
            detail = detail,
            success = success,
        )
        _history.value = (listOf(entry) + _history.value).take(100)
    }

    private suspend fun connectWebSocketAndWait(host: String): Boolean {
        val token = authStore.authToken ?: return false
        val fingerprint = authStore.pcCertFingerprint ?: return false
        val port = portOverride ?: authStore.pcPort
        val client = getPinnedClient(fingerprint)

        val openedDeferred = CompletableDeferred<Boolean>()
        val closedDeferred = CompletableDeferred<Unit>()
        var pingJob: Job? = null

        val request = Request.Builder()
            .url("wss://$host:$port/ws")
            .header("Authorization", "Bearer $token")
            .build()

        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    activeRelayClient?.close()
                    activeRelayClient = null
                    activeWebSocket = webSocket
                    lastDirectWsActivityMs = System.currentTimeMillis()
                    authStore.addOrPromoteHost(host)
                    val snapshot = networkMonitor.refresh()
                    val transport = NetworkMonitor.resolveTransport(host, snapshot)
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.CONNECTED,
                        transport = transport,
                        connectedHost = host,
                        pcName = authStore.pcName,
                    )
                    webSocket.send(
                        Protocol.buildHelloJson(
                            deviceId = authStore.getOrCreateDeviceId(),
                            deviceName = authStore.getDeviceName(),
                            transport = transport,
                            isMetered = authStore.effectiveMeteredForPc(snapshot.isMetered),
                            androidPort = Protocol.ANDROID_PORT,
                        ),
                    )
                    if (presentationQuiet) webSocket.send(Protocol.buildPresentationStateJson(true))
                    batteryStatusProvider()?.takeIf { it.isValid }?.let { status ->
                        webSocket.send(
                            Protocol.buildDeviceStatusJson(
                                batteryLevel = status.level,
                                isCharging = status.isCharging,
                            ),
                        )
                    }
                    pingJob = scope.launch {
                        while (isActive) {
                            val intervalMs = BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(
                                powerProfileProvider(),
                            )
                            val elapsedMs = (System.currentTimeMillis() - lastDirectWsActivityMs).coerceAtLeast(0L)
                            val waitMs = (intervalMs - elapsedMs).coerceAtLeast(1_000L)
                            withTimeoutOrNull(waitMs) { directPingWakeSignal.receive() }
                            if (!isActive) break
                            val currentIntervalMs = BatteryOptimizationPolicy.resolveDirectWsPingIntervalMs(
                                powerProfileProvider(),
                            )
                            val nowMs = System.currentTimeMillis()
                            if (BatteryOptimizationPolicy.shouldSendIdlePing(lastDirectWsActivityMs, nowMs, currentIntervalMs)) {
                                if (webSocket.send(Protocol.buildPingJson(nowMs, currentIntervalMs))) {
                                    lastDirectWsActivityMs = nowMs
                                }
                            }
                        }
                    }
                    openedDeferred.complete(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastDirectWsActivityMs = System.currentTimeMillis()
                    directWsInboundCount.incrementAndGet()
                    handleInboundWsText(text) { reply -> webSocket.send(reply) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    pingJob?.cancel()
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    openedDeferred.complete(false)
                    closedDeferred.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    pingJob?.cancel()
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    openedDeferred.complete(false)
                    closedDeferred.complete(Unit)
                }
            },
        )

        val opened = withTimeoutOrNull(5_000L) { openedDeferred.await() } ?: false
        if (!opened) {
            ws.cancel()
            return false
        }

        closedDeferred.await()
        onWebSocketDisconnected()
        return true
    }

    private suspend fun connectRelayAndWait(): Boolean {
        // トークンと中継先は、必ず同じ PC のものを使う（途中で PC が切り替わっても混ざらないように）
        val pc = authStore.getActivePc() ?: return false
        val token = pc.authToken.takeIf { it.isNotBlank() } ?: return false
        val relayUrl = authStore.relayUrlOf(pc).takeIf { it.isNotBlank() } ?: return false
        if (!authStore.relayEnabled) return false

        lateinit var client: RelayClient
        client = RelayClient(
            relayUrl = relayUrl,
            authToken = token,
            tlsIdentityProvider = tlsIdentityProvider,
            localPortProvider = localServerPortProvider,
            onWsJsonReceived = { text ->
                handleInboundWsText(text) { reply -> client.sendWsJson(reply) }
            },
            onScreenFrameReceived = { payload ->
                relayScreenFrameListener?.invoke(payload)
            },
            onPeerOnlineChanged = { online ->
                if (online) {
                    val snapshot = networkMonitor.refresh()
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.CONNECTED,
                        transport = Protocol.TransportType.RELAY,
                        connectedHost = Protocol.RELAY_VIRTUAL_HOST,
                        pcName = authStore.pcName,
                    )
                    client.sendWsJson(
                        Protocol.buildHelloJson(
                            deviceId = authStore.getOrCreateDeviceId(),
                            deviceName = authStore.getDeviceName(),
                            transport = Protocol.TransportType.RELAY,
                            isMetered = authStore.effectiveMeteredForPc(snapshot.isMetered),
                            androidPort = Protocol.ANDROID_PORT,
                            lanIps = snapshot.directIps,
                        ),
                    )
                    startLanRetry(client)
                    if (presentationQuiet) client.sendWsJson(Protocol.buildPresentationStateJson(true))
                    batteryStatusProvider()?.takeIf { it.isValid }?.let { status ->
                        client.sendWsJson(
                            Protocol.buildDeviceStatusJson(
                                batteryLevel = status.level,
                                isCharging = status.isCharging,
                            ),
                        )
                    }
                } else {
                    flushRelayMouseMoveLocked()
                    relayDisconnectedListener?.invoke()
                    onWebSocketDisconnected()
                    if (activeRelayClient === client &&
                        _connectionState.value.transport.viaRelayTunnel
                    ) {
                        _connectionState.value = ConnectionState(
                            status = ConnectionStatus.CONNECTING,
                            transport = Protocol.TransportType.RELAY,
                            pcName = authStore.pcName,
                            lastError = "クラウド中継で PC のオンライン待機中",
                        )
                    }
                }
            },
            sharedRelayHttpClient = sharedRelayHttpClient,
            sharedLocalClientProvider = ::getLocalLoopbackClient,
            powerProfileProvider = powerProfileProvider,
            // 購入の情報や無料コードは公式の中継にだけ送る
            entitlementHeaderProvider = { if (isOfficialRelay(relayUrl)) entitlementHeaderProvider() else null },
            p2pHostFactory = p2pHostFactory,
            onP2pOpenChanged = { open -> handleP2pOpenChanged(client, open) },
        )
        activeRelayClient = client
        _connectionState.value = ConnectionState(
            status = ConnectionStatus.CONNECTING,
            transport = Protocol.TransportType.RELAY,
            pcName = authStore.pcName,
            lastError = "クラウド中継へ接続中...",
        )
        return try {
            client.connectAndWait()
        } finally {
            if (client.entitlementRequired) {
                // 402: 資格が変わる（購入・コード入力）まで、短い間隔で再試行しない
                relayBlockedUntilMs = nowProvider() + Entitlement.REQUIRED_RETRY_INTERVAL_MS
                _connectionState.value = ConnectionState(
                    status = ConnectionStatus.DISCONNECTED,
                    transport = Protocol.TransportType.DISCONNECTED,
                    pcName = authStore.pcName,
                    lastError = Entitlement.REQUIRED_MESSAGE,
                )
            }
            flushRelayMouseMoveLocked()
            lanRetryJob?.cancel()
            if (activeRelayClient === client) {
                activeRelayClient = null
            }
            client.close()
            relayDisconnectedListener?.invoke()
            onWebSocketDisconnected()
        }
    }

    /**
     * P2P が開いた・閉じたとき。接続の経路表示を p2p / relay に切り替え、PC へも network_status で知らせる
     * （PC は自分で見ている P2P の状態を優先するが、端末の報告も同じ値にそろえる）。
     */
    private fun handleP2pOpenChanged(client: RelayClient, open: Boolean) {
        if (activeRelayClient !== client) return
        val state = _connectionState.value
        if (state.status == ConnectionStatus.CONNECTED && state.transport.viaRelayTunnel) {
            notifyNetworkStatus()
        }
        relayP2pListener?.invoke(open)
    }

    private fun hasRecentDirectDiscovery(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (pendingPromotedDirectHost != null) return true
        val ts = lastDirectDiscoveryAtMs
        return ts > 0L && (nowMs - ts) in 0L..BatteryOptimizationPolicy.DIRECT_DISCOVERY_FRESH_MS
    }

    /**
     * 中継・P2P の間、Wi-Fi などにつながっていれば、間隔を空けながら LAN を試し直す。
     * ネットワークの変化や PC の発見を一度逃すと、同じ Wi-Fi にいても P2P のまま戻れなかったため。
     */
    private fun startLanRetry(client: RelayClient) {
        lanRetryJob?.cancel()
        lanRetryJob = scope.launch {
            var attempt = 0
            while (isActive) {
                delay(lanRetryIntervalProvider(attempt++))
                if (activeRelayClient !== client) return@launch
                // PC 画面を見ている間は、切り替えで映像を止めないよう見送る
                if (relayScreenFrameListener != null) continue
                if (networkMonitor.refresh().hasLocalDirectInterface) tryPromoteDirectFromRelay()
            }
        }
    }

    private fun tryPromoteDirectFromRelay(priorityHosts: List<String> = emptyList()) {
        if (activeRelayClient == null) return
        val fingerprint = authStore.pcCertFingerprint ?: return
        if (promoteJob?.isActive == true && priorityHosts.isEmpty()) return
        promoteJob?.cancel()
        promoteJob = scope.launch {
            if (priorityHosts.isEmpty() && BatteryOptimizationPolicy.shouldSkipDirectLanCandidates(
                    snapshot = networkMonitor.refresh(),
                    canUseRelay = true,
                    hasDirectDiscovery = hasRecentDirectDiscovery(),
                )
            ) {
                return@launch
            }
            val port = portOverride ?: authStore.pcPort
            val hosts = (priorityHosts + collectCandidateHosts()).distinct()
            if (hosts.isEmpty()) return@launch
            val probeClient = getPinnedClient(fingerprint).newBuilder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
            for (host in hosts) {
                if (!isActive || activeRelayClient == null) return@launch
                val req = Request.Builder().url("https://$host:$port/api/health").get().build()
                val reachable = runCatching {
                    probeClient.newCall(req).execute().use { it.isSuccessful }
                }.getOrDefault(false)
                if (reachable) {
                    // ファイルの送受信中に中継を閉じると失敗するので、終わるまで待つ
                    while (activeRelayClient?.hasActiveTransfers() == true) delay(500L)
                    if (activeRelayClient == null) return@launch
                    authStore.addOrPromoteHost(host)
                    pendingPromotedDirectHost = host
                    lastDirectDiscoveryAtMs = System.currentTimeMillis()
                    activeRelayClient?.close()
                    activeRelayClient = null
                    reconnectSignal.trySend(Unit)
                    return@launch
                }
            }
        }
    }

    private fun flushRelayMouseMoveLocked() {
        val (dx, dy) = synchronized(relayMoveLock) {
            val x = relayMoveAccumDx
            val y = relayMoveAccumDy
            relayMoveAccumDx = 0
            relayMoveAccumDy = 0
            x to y
        }
        if (dx != 0 || dy != 0) {
            activeRelayClient?.sendWsJson(
                Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.MouseMove(dx, dy)),
            )
        }
    }

    private fun flushRelayLaserMoveLocked() {
        val (dx, dy) = synchronized(relayLaserLock) {
            val x = relayLaserAccumDx
            val y = relayLaserAccumDy
            relayLaserAccumDx = 0f
            relayLaserAccumDy = 0f
            x to y
        }
        if (dx != 0f || dy != 0f) {
            activeRelayClient?.sendWsJson(
                Protocol.buildRemoteInputJson(Protocol.RemoteInputCommand.LaserMove(dx, dy)),
            )
        }
    }

    private suspend fun sendHttpViaRelay(
        relay: RelayClient,
        method: String,
        path: String,
        headers: Map<String, String>,
        contentLength: Long,
        bodyStreamProvider: (() -> InputStream?)?,
        failurePrefix: String,
    ): Result<String> = runCatching {
        val resp = relay.sendHttpRequest(
            method = method,
            path = path,
            headers = headers,
            contentLength = contentLength,
            bodyStreamProvider = bodyStreamProvider,
        )
        if (resp.status == 401) {
            throw UnauthorizedPairException("認証エラー (401)")
        }
        if (resp.status !in 200..299) {
            throw IOException("$failurePrefix (${resp.status})")
        }
        String(resp.body, StandardCharsets.UTF_8)
    }

    private fun handleInboundWsText(text: String, sendReply: (String) -> Unit) {
        when (val event = Protocol.parseWsInboundEvent(text)) {
            is Protocol.WsInboundEvent.Ping -> {
                sendReply(Protocol.buildPongJson(event.ts))
            }
            is Protocol.WsInboundEvent.OpenUrl -> {
                val validUrl = Protocol.normalizeHttpUrl(event.url)
                if (validUrl != null) {
                    recordIncomingHistory("URL", validUrl, "PC から受信して開きました")
                    onOpenUrlFromPc(validUrl)
                }
            }
            is Protocol.WsInboundEvent.ClipboardSync -> {
                if (event.origin != Protocol.ORIGIN_ANDROID &&
                    event.kind == Protocol.CLIPBOARD_KIND_TEXT
                ) {
                    recordIncomingHistory(
                        "クリップボード",
                        event.text.take(60),
                        "PC から受信してコピーしました",
                    )
                    onClipboardTextFromPc(event.text, event.hash, event.origin)
                }
            }
            is Protocol.WsInboundEvent.NotificationReply -> {
                onNotificationReplyFromPc(event.key, event.text)
            }
            is Protocol.WsInboundEvent.FindPhone -> {
                onFindPhoneFromPc(event.action)
            }
            is Protocol.WsInboundEvent.PhoneScreenControlEvent -> {
                onPhoneScreenControlFromPc(event.control)
            }
            is Protocol.WsInboundEvent.PhoneControlEvent -> {
                onPhoneControlFromPc(event.command)
            }
            is Protocol.WsInboundEvent.SeamlessCursorStateEvent -> {
                onSeamlessCursorStateFromPc(event.state)
            }
            is Protocol.WsInboundEvent.SeamlessCursorEventInbound -> {
                onSeamlessCursorEventFromPc(event.event)
            }
            is Protocol.WsInboundEvent.CameraScanRequestEvent -> {
                onCameraScanRequestFromPc(event.request)
            }
            is Protocol.WsInboundEvent.RemoteInputError -> {
                _lastRemoteInputError.value = System.currentTimeMillis() to event.message
            }
            is Protocol.WsInboundEvent.Pong,
            is Protocol.WsInboundEvent.Unknown,
            null,
            -> Unit
        }
    }

    private fun collectCandidateHosts(): List<String> = buildList {
        _connectionState.value.connectedHost
            ?.takeIf { it != Protocol.RELAY_VIRTUAL_HOST }
            ?.let { add(it) }
        // LinkedHashSet.reversed() は Android 15 以降にしかなく、それより古い OS では落ちる。List にしてから逆順にする
        synchronized(mdnsHosts) {
            mdnsHosts.toList().asReversed().forEach { if (it !in this) add(it) }
        }
        synchronized(knockHosts) {
            knockHosts.toList().asReversed().forEach { if (it !in this) add(it) }
        }
        authStore.manualPcIp?.let { if (it !in this) add(it) }
        authStore.getLastHosts().forEach { if (it !in this) add(it) }
    }

    @Synchronized
    private fun getPinnedClient(fingerprint: String): OkHttpClient {
        val normalized = Protocol.normalizeFingerprint(fingerprint)
        val existing = cachedPinnedClient
        if (existing != null && cachedClientFingerprint == normalized) {
            return existing
        }
        val created = TlsHelper.createPinnedOkHttpClient(normalized) {
            connectTimeout(4, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
            writeTimeout(60, TimeUnit.SECONDS)
        }
        cachedClientFingerprint = normalized
        cachedPinnedClient = created
        return created
    }

    @Synchronized
    private fun getLocalLoopbackClient(fingerprint: String): OkHttpClient {
        val normalized = Protocol.normalizeFingerprint(fingerprint)
        val existing = cachedLocalLoopbackClient
        if (existing != null && cachedLocalLoopbackFingerprint == normalized) {
            return existing
        }
        val created = TlsHelper.createPinnedOkHttpClient(normalized) {
            connectTimeout(5, TimeUnit.SECONDS)
            readTimeout(60, TimeUnit.SECONDS)
            writeTimeout(60, TimeUnit.SECONDS)
        }
        cachedLocalLoopbackFingerprint = normalized
        cachedLocalLoopbackClient = created
        return created
    }

    class UnauthorizedPairException(message: String) : IOException(message)

    /** PC がペアリングを断った（409 device_limit_reached など）。message は PC の説明 */
    class PairRejectedException(message: String) : IOException(message)
}
