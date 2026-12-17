package app.linkflow.android.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit

/**
 * PC 側サーバーの wss://<pc>:51820/ws/pc-screen へ接続し、
 * バイナリ JPEG フレーム（第 8.1 節）を受信・デコードして UI へ配信するクライアント。
 * 画面離脱時に disconnect() することで PC 側キャプチャを確実に停止できる。
 */
class PcScreenViewerClient(
    private val authStore: AuthStore,
    private val pcClient: PcClient,
    private val portOverride: Int? = null,
) {

    enum class ConnectionState(val displayLabel: String) {
        DISCONNECTED("未接続"),
        CONNECTING("接続中..."),
        CONNECTED("ミラーリング中"),
        ERROR("接続エラー"),
    }

    data class ViewerStatus(
        val state: ConnectionState = ConnectionState.DISCONNECTED,
        val quality: String = Protocol.SCREEN_QUALITY_NORMAL,
        val connectedHost: String? = null,
        val errorMessage: String? = null,
        /** クラウド中継のトンネル経由か（中継のみは画質が省データに固定され、P2P のときだけ高画質を選べる） */
        val viaRelay: Boolean = false,
        /** P2P で直接つながっているか */
        val p2p: Boolean = false,
    )

    data class PcScreenFrame(
        val width: Int,
        val height: Int,
        val bitmap: Bitmap,
        val receivedAtMs: Long = System.currentTimeMillis(),
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(ViewerStatus())
    val status: StateFlow<ViewerStatus> = _status.asStateFlow()

    private val _currentFrame = MutableStateFlow<PcScreenFrame?>(null)
    val currentFrame: StateFlow<PcScreenFrame?> = _currentFrame.asStateFlow()

    private var connectJob: Job? = null
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var isUsingRelay: Boolean = false
    private var cachedFingerprint: String? = null
    private var cachedClient: OkHttpClient? = null

    fun connect(initialQuality: String = _status.value.quality) {
        val normalizedQuality = Protocol.normalizeScreenQuality(initialQuality)
        val token = authStore.authToken
        val fingerprint = authStore.pcCertFingerprint
        if (token.isNullOrBlank() || fingerprint.isNullOrBlank()) {
            _status.value = ViewerStatus(
                state = ConnectionState.ERROR,
                quality = normalizedQuality,
                errorMessage = "PC とペアリングされていません",
            )
            return
        }

        val currentState = _status.value.state
        if ((currentState == ConnectionState.CONNECTING || currentState == ConnectionState.CONNECTED) &&
            (connectJob?.isActive == true || isUsingRelay)
        ) {
            setQuality(normalizedQuality)
            return
        }

        disconnect(clearFrame = false)

        if (pcClient.isRelayConnected()) {
            // 中継・P2P どちらも初期画質は省データ（low）。P2P のときだけ、ユーザーが高画質へ切り替えられる
            val relayQuality = Protocol.SCREEN_QUALITY_LOW
            isUsingRelay = true
            pcClient.setRelayScreenListeners(
                onFrame = { bytes -> decodeAndEmitFrame(bytes) },
                onDisconnected = {
                    if (isUsingRelay) {
                        isUsingRelay = false
                        pcClient.setRelayScreenListeners(null, null)
                        if (_status.value.state == ConnectionState.CONNECTED) {
                            _status.value = _status.value.copy(
                                state = ConnectionState.DISCONNECTED,
                                connectedHost = null,
                            )
                        }
                    }
                },
                onP2pChanged = { open -> onRelayP2pChanged(open) },
            )
            val sent = pcClient.sendRelayScreenControl("start", relayQuality)
            if (sent) {
                val p2p = pcClient.isP2pActive()
                _status.value = ViewerStatus(
                    state = ConnectionState.CONNECTED,
                    quality = relayQuality,
                    connectedHost = if (p2p) "P2P" else "クラウド中継",
                    viaRelay = true,
                    p2p = p2p,
                )
            } else {
                isUsingRelay = false
                pcClient.setRelayScreenListeners(null, null)
                _status.value = ViewerStatus(
                    state = ConnectionState.ERROR,
                    quality = relayQuality,
                    errorMessage = "クラウド中継での PC 画面開始に失敗しました",
                )
            }
            return
        }

        val hosts = pcClient.getCandidateHosts()
        if (hosts.isEmpty()) {
            _status.value = ViewerStatus(
                state = ConnectionState.ERROR,
                quality = normalizedQuality,
                errorMessage = "接続先 PC のアドレスが不明です",
            )
            return
        }

        _status.value = ViewerStatus(
            state = ConnectionState.CONNECTING,
            quality = normalizedQuality,
        )

        connectJob = scope.launch {
            val port = portOverride ?: authStore.pcPort
            val client = getPinnedClient(fingerprint)
            var connected = false
            for (host in hosts) {
                if (!isActive) break
                if (connectToHost(client, host, port, token)) {
                    connected = true
                    break
                }
            }
            if (!connected && isActive) {
                _status.value = _status.value.copy(
                    state = ConnectionState.ERROR,
                    connectedHost = null,
                    errorMessage = "PC 画面ストリームに接続できませんでした",
                )
            }
        }
    }

    fun disconnect(clearFrame: Boolean = true) {
        connectJob?.cancel()
        connectJob = null
        if (isUsingRelay) {
            isUsingRelay = false
            pcClient.setRelayScreenListeners(null, null)
            pcClient.sendRelayScreenControl("stop", _status.value.quality)
        }
        activeWebSocket?.close(1000, "viewer_closed")
        activeWebSocket = null
        if (clearFrame) {
            _currentFrame.value = null
        }
        _status.value = _status.value.copy(
            state = ConnectionState.DISCONNECTED,
            connectedHost = null,
            errorMessage = null,
            viaRelay = false,
            p2p = false,
        )
    }

    /**
     * P2P が開いた・閉じたとき（中継のトンネル経由で見ている間だけ）。
     * 閉じて中継に戻ると PC は画質を省データへ戻すので、表示もそろえる。
     */
    private fun onRelayP2pChanged(open: Boolean) {
        if (!isUsingRelay) return
        val current = _status.value
        _status.value = if (open) {
            current.copy(p2p = true, connectedHost = "P2P")
        } else {
            current.copy(p2p = false, connectedHost = "クラウド中継", quality = Protocol.SCREEN_QUALITY_LOW)
        }
    }

    fun setQuality(quality: String) {
        val normalized = Protocol.normalizeScreenQuality(quality)
        if (isUsingRelay) {
            // 中継のみのときは PC 側が省データに固定しているので、高画質は要求しない（P2P のときだけ反映する）
            val effective = if (_status.value.p2p) normalized else Protocol.SCREEN_QUALITY_LOW
            _status.value = _status.value.copy(quality = effective)
            pcClient.sendRelayScreenControl("quality", effective)
            return
        }
        _status.value = _status.value.copy(quality = normalized)
        activeWebSocket?.send(Protocol.buildPcScreenQualityJson(normalized))
    }

    private suspend fun connectToHost(
        client: OkHttpClient,
        host: String,
        port: Int,
        token: String,
    ): Boolean {
        val openedDeferred = CompletableDeferred<Boolean>()
        val closedDeferred = CompletableDeferred<Unit>()

        val request = Request.Builder()
            .url("wss://$host:$port/ws/pc-screen")
            .header("Authorization", "Bearer $token")
            .build()

        val ws = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    activeWebSocket = webSocket
                    val currentQuality = _status.value.quality
                    webSocket.send(Protocol.buildPcScreenQualityJson(currentQuality))
                    _status.value = ViewerStatus(
                        state = ConnectionState.CONNECTED,
                        quality = currentQuality,
                        connectedHost = host,
                    )
                    openedDeferred.complete(true)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    decodeAndEmitFrame(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    if (!openedDeferred.isCompleted) {
                        openedDeferred.complete(false)
                    } else if (_status.value.state == ConnectionState.CONNECTED) {
                        _status.value = _status.value.copy(
                            state = ConnectionState.DISCONNECTED,
                            connectedHost = null,
                        )
                    }
                    closedDeferred.complete(Unit)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeWebSocket === webSocket) activeWebSocket = null
                    if (!openedDeferred.isCompleted) {
                        openedDeferred.complete(false)
                    } else {
                        _status.value = _status.value.copy(
                            state = ConnectionState.ERROR,
                            connectedHost = null,
                            errorMessage = t.message ?: "受信中に切断されました",
                        )
                    }
                    closedDeferred.complete(Unit)
                }
            },
        )

        val opened = withTimeoutOrNull(4_000L) { openedDeferred.await() } ?: false
        if (!opened) {
            ws.cancel()
            return false
        }
        closedDeferred.await()
        return true
    }

    private fun decodeAndEmitFrame(rawBytes: ByteArray) {
        val frame = Protocol.unpackScreenFrame(rawBytes) ?: return
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(frame.jpegBytes, 0, frame.jpegBytes.size)
        }.getOrNull() ?: return
        _currentFrame.value = PcScreenFrame(
            width = frame.width,
            height = frame.height,
            bitmap = bitmap,
        )
    }

    @Synchronized
    private fun getPinnedClient(fingerprint: String): OkHttpClient {
        val normalized = Protocol.normalizeFingerprint(fingerprint)
        val existing = cachedClient
        if (existing != null && cachedFingerprint == normalized) {
            return existing
        }
        val created = TlsHelper.createPinnedOkHttpClient(normalized) {
            connectTimeout(4, TimeUnit.SECONDS)
            readTimeout(30, TimeUnit.SECONDS)
            writeTimeout(15, TimeUnit.SECONDS)
        }
        cachedFingerprint = normalized
        cachedClient = created
        return created
    }
}
