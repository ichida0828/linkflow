package app.linkflow.android.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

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
    private val portOverride: Int? = null,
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

    private val _history = MutableStateFlow<List<TransferHistoryItem>>(emptyList())
    val history: StateFlow<List<TransferHistoryItem>> = _history.asStateFlow()

    private val _lastRemoteInputError = MutableStateFlow<Pair<Long, String>?>(null)
    val lastRemoteInputError: StateFlow<Pair<Long, String>?> = _lastRemoteInputError.asStateFlow()

    private val asyncFallbackLock = Any()
    private var asyncFallbackInFlight = false
    private var pendingAsyncCommand: Protocol.RemoteInputCommand? = null

    private val mdnsHosts = LinkedHashSet<String>()
    private val knockHosts = LinkedHashSet<String>()
    private val reconnectSignal = Channel<Unit>(Channel.CONFLATED)

    private var connectionLoopJob: Job? = null
    private var activeWebSocket: WebSocket? = null
    private var cachedClientFingerprint: String? = null
    private var cachedPinnedClient: OkHttpClient? = null

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetMediaType = "application/octet-stream".toMediaType()
    private val pngMediaType = "image/png".toMediaType()

    /**
     * ペアリング URI から得た情報を使って PC の /api/pair を実行する。
     */
    suspend fun pair(payload: Protocol.PairingPayload): Result<Protocol.PairResponse> =
        withContext(Dispatchers.IO) {
            val identity = tlsIdentityProvider()
            val snapshot = networkMonitor.refresh()
            val client = getPinnedClient(payload.certFingerprint)
            val requestBodyJson = Protocol.PairRequest(
                pairToken = payload.pairToken,
                deviceId = authStore.getOrCreateDeviceId(),
                deviceName = authStore.getDeviceName(),
                androidPort = Protocol.ANDROID_PORT,
                androidCertFingerprint = identity.fingerprint,
                tailscaleIp = snapshot.tailscaleIp,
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
                        if (!resp.isSuccessful) {
                            throw IOException("ペアリング失敗 (${resp.code})")
                        }
                        Protocol.PairResponse.fromJson(JSONObject(body))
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
                        pcTailscaleIp = pairRes.pcTailscaleIp,
                    )
                    recordHistory(
                        direction = Direction.OUTGOING,
                        kindLabel = "ペアリング",
                        title = pairRes.pcName,
                        detail = "$host とペアリングしました",
                        success = true,
                    )
                    reconnectNow()
                    return@withContext Result.success(pairRes)
                } else {
                    val err = outcome.exceptionOrNull()
                    if (err is UnauthorizedPairException) {
                        return@withContext Result.failure(err)
                    }
                    lastError = err
                }
            }

            Result.failure(lastError ?: IOException("PC に接続できませんでした"))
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
                if (candidates.isEmpty()) {
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        transport = Protocol.TransportType.DISCONNECTED,
                        pcName = authStore.pcName,
                        lastError = "接続先ホストが未登録です",
                    )
                    withTimeoutOrNull(5_000L) { reconnectSignal.receive() }
                    continue
                }

                _connectionState.value = _connectionState.value.copy(
                    status = ConnectionStatus.CONNECTING,
                    pcName = authStore.pcName,
                    lastError = null,
                )

                var connectedDuringPass = false
                for (host in candidates) {
                    if (!isActive || !authStore.isPaired()) break
                    val succeeded = connectWebSocketAndWait(host)
                    if (succeeded) {
                        connectedDuringPass = true
                        backoffMs = 1_000L
                        break
                    }
                }

                if (!connectedDuringPass && isActive) {
                    _connectionState.value = ConnectionState(
                        status = ConnectionStatus.DISCONNECTED,
                        transport = Protocol.TransportType.DISCONNECTED,
                        pcName = authStore.pcName,
                        lastError = "PC を探索中（LAN / テザリング / Tailscale）",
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
        activeWebSocket?.close(1000, "service_stopped")
        activeWebSocket = null
        onWebSocketDisconnected()
        _connectionState.value = ConnectionState(
            status = ConnectionStatus.DISCONNECTED,
            transport = Protocol.TransportType.DISCONNECTED,
            pcName = authStore.pcName,
        )
    }

    fun reconnectNow() {
        activeWebSocket?.cancel()
        reconnectSignal.trySend(Unit)
    }

    fun onMdnsHostFound(host: String, port: Int, pcId: String?) {
        val expectedPcId = authStore.pcId
        if (!expectedPcId.isNullOrEmpty() && !pcId.isNullOrEmpty() && pcId != expectedPcId) {
            return
        }
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return
        synchronized(mdnsHosts) {
            mdnsHosts.remove(trimmed)
            mdnsHosts.add(trimmed)
        }
        if (port in 1..65535 && portOverride == null) {
            authStore.pcPort = port
        }
        authStore.addOrPromoteHost(trimmed)
        if (_connectionState.value.status != ConnectionStatus.CONNECTED) {
            reconnectNow()
        }
    }

    fun onKnockReceived(hosts: List<String>, port: Int, remoteIp: String?) {
        synchronized(knockHosts) {
            if (!remoteIp.isNullOrBlank()) {
                knockHosts.remove(remoteIp)
                knockHosts.add(remoteIp)
                authStore.addOrPromoteHost(remoteIp)
            }
            hosts.forEach { h ->
                val trimmed = h.trim()
                if (trimmed.isNotEmpty()) {
                    knockHosts.remove(trimmed)
                    knockHosts.add(trimmed)
                    authStore.addOrPromoteHost(trimmed)
                }
            }
        }
        if (port in 1..65535 && portOverride == null) {
            authStore.pcPort = port
        }
        reconnectNow()
    }

    fun notifyNetworkStatus() {
        val ws = activeWebSocket ?: return
        val snapshot = networkMonitor.refresh()
        val transport = NetworkMonitor.resolveTransport(
            _connectionState.value.connectedHost,
            snapshot,
        )
        _connectionState.value = _connectionState.value.copy(transport = transport)
        val msg = Protocol.buildNetworkStatusJson(
            transport = transport,
            isMetered = authStore.effectiveMeteredForPc(snapshot.isMetered),
            tailscaleIp = snapshot.tailscaleIp,
        )
        ws.send(msg)
    }

    fun notifyPhotoAdded(item: Protocol.PhotoItem) {
        val ws = activeWebSocket ?: return
        ws.send(Protocol.buildPhotoAddedJson(item))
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
        val ws = activeWebSocket
        if (ws != null && ws.send(msg)) {
            recordHistory(
                direction = Direction.OUTGOING,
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
            recordHistory(
                direction = Direction.OUTGOING,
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
                recordHistory(
                    direction = Direction.OUTGOING,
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
        val ws = activeWebSocket ?: return false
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
        return ws.send(json)
    }

    fun sendNotificationRemoved(key: String): Boolean {
        val ws = activeWebSocket ?: return false
        return ws.send(Protocol.buildNotificationRemovedJson(key))
    }

    fun sendDeviceStatus(batteryLevel: Int, isCharging: Boolean): Boolean {
        if (batteryLevel !in 0..100) return false
        val ws = activeWebSocket ?: return false
        return ws.send(Protocol.buildDeviceStatusJson(batteryLevel = batteryLevel, isCharging = isCharging))
    }

    fun sendPhoneScreenState(
        active: Boolean,
        width: Int = 0,
        height: Int = 0,
        reason: String? = null,
    ): Boolean {
        val ws = activeWebSocket ?: return false
        return ws.send(
            Protocol.buildPhoneScreenStateJson(
                active = active,
                width = width,
                height = height,
                reason = reason,
            ),
        )
    }

    fun getCandidateHosts(): List<String> = collectCandidateHosts()

    /**
     * リモコン入力を PC へ送信する（WS 優先、未接続時は REST /api/remote-input へフォールバック）。
     */
    suspend fun sendRemoteInput(command: Protocol.RemoteInputCommand): Result<Unit> {
        val ws = activeWebSocket
        if (ws != null && ws.send(Protocol.buildRemoteInputJson(command))) {
            return Result.success(Unit)
        }
        val payload = command.toJson(includeType = true).toString()
        return postJsonToPc("/api/remote-input", payload).map { Unit }
    }

    /**
     * 高頻度リモコン入力（マウス移動・スクロール等）を UI をブロックせず非同期送信する。
     * WS 未接続時の REST フォールバックは同時 1 リクエストに制限し、待機中の移動・スクロールを合算する。
     */
    fun sendRemoteInputAsync(command: Protocol.RemoteInputCommand) {
        val ws = activeWebSocket
        if (ws != null && ws.send(Protocol.buildRemoteInputJson(command))) {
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
        streamProvider: () -> InputStream?,
    ): Result<Protocol.UploadResponse> = withContext(Dispatchers.IO) {
        val token = authStore.authToken
            ?: return@withContext Result.failure(IllegalStateException("PC とペアリングされていません"))
        val fingerprint = authStore.pcCertFingerprint
            ?: return@withContext Result.failure(IllegalStateException("PC の証明書情報がありません"))
        val hosts = collectCandidateHosts()
        if (hosts.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("接続先 PC のアドレスが不明です"))
        }

        val client = getPinnedClient(fingerprint)
        val port = portOverride ?: authStore.pcPort
        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
        val normalizedScanRequestId = scanRequestId?.trim()?.takeIf { it.isNotEmpty() }

        var lastError: Throwable? = null
        for (host in hosts) {
            val requestBody = object : RequestBody() {
                override fun contentType() = octetMediaType
                override fun contentLength(): Long = if (size >= 0L) size else -1L
                override fun writeTo(sink: BufferedSink) {
                    val input = streamProvider()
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

            val attempt = runCatching {
                client.newCall(req).execute().use { resp ->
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

            if (attempt.isSuccess) {
                val res = attempt.getOrThrow()
                authStore.addOrPromoteHost(host)
                recordHistory(
                    direction = Direction.OUTGOING,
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

        recordHistory(
            direction = Direction.OUTGOING,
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
            val hosts = collectCandidateHosts()
            if (hosts.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("接続先 PC のアドレスが不明です"))
            }

            val client = getPinnedClient(fingerprint)
            val port = portOverride ?: authStore.pcPort
            val payload = JSONObject().put("url", normalizedUrl).toString()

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
                    recordHistory(
                        direction = Direction.OUTGOING,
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

            recordHistory(
                direction = Direction.OUTGOING,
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
                    activeWebSocket = webSocket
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
                            tailscaleIp = snapshot.tailscaleIp,
                        ),
                    )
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
                            delay(Protocol.PING_INTERVAL_MS)
                            webSocket.send(Protocol.buildPingJson())
                        }
                    }
                    openedDeferred.complete(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val event = Protocol.parseWsInboundEvent(text)) {
                        is Protocol.WsInboundEvent.Ping -> {
                            webSocket.send(Protocol.buildPongJson(event.ts))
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

    private fun collectCandidateHosts(): List<String> = buildList {
        _connectionState.value.connectedHost?.let { add(it) }
        synchronized(mdnsHosts) {
            mdnsHosts.reversed().forEach { if (it !in this) add(it) }
        }
        synchronized(knockHosts) {
            knockHosts.reversed().forEach { if (it !in this) add(it) }
        }
        authStore.manualPcIp?.let { if (it !in this) add(it) }
        authStore.getLastHosts().forEach { if (it !in this) add(it) }
        authStore.pcTailscaleIp?.let { if (it !in this) add(it) }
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

    class UnauthorizedPairException(message: String) : IOException(message)
}
