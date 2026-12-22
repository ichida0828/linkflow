package app.linkflow.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcClientTest {

    private lateinit var mockServer: MockWebServer
    private lateinit var pcIdentity: TlsHelper.DeviceTlsIdentity
    private lateinit var androidIdentity: TlsHelper.DeviceTlsIdentity
    private lateinit var authStore: AuthStore
    private lateinit var pcClient: PcClient

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("pc_client_test_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        pcIdentity = TlsHelper.generateSelfSignedIdentity()
        androidIdentity = TlsHelper.generateSelfSignedIdentity()

        mockServer = MockWebServer()
        mockServer.useHttps(TlsHelper.createIdentitySslSocketFactory(pcIdentity), false)
        mockServer.start()

        authStore = AuthStore(prefs)
        val networkMonitor = NetworkMonitor(context)
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = networkMonitor,
            tlsIdentityProvider = { androidIdentity },
            portOverride = mockServer.port,
        )
    }

    @After
    fun tearDown() {
        pcClient.stop()
        mockServer.shutdown()
    }

    @Test
    fun pair_sendsPinnedHttpsRequestAndPersistsAuth() = runBlocking {
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"authToken":"tok-64hex","pcId":"pc-uuid","pcName":"WORK-PC"}""",
                ),
        )

        val payload = Protocol.PairingPayload(
            version = 1,
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            hosts = listOf("127.0.0.1"),
            port = mockServer.port,
            pairToken = "pair-token-abc",
            certFingerprint = pcIdentity.fingerprint,
            relayUrl = "https://relay.example.workers.dev",
        )

        val result = pcClient.pair(payload)
        assertTrue(result.isSuccess)
        assertTrue(authStore.isPaired())
        assertEquals("tok-64hex", authStore.authToken)
        assertEquals("WORK-PC", authStore.pcName)
        assertEquals("https://relay.example.workers.dev", authStore.relayUrl)

        val recorded = mockServer.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/pair", recorded.path)
        val reqJson = JSONObject(recorded.body.readUtf8())
        assertEquals("pair-token-abc", reqJson.getString("pairToken"))
        assertEquals(androidIdentity.fingerprint, reqJson.getString("androidCertFingerprint"))
        assertEquals(Protocol.ANDROID_PORT, reqJson.getInt("androidPort"))
    }

    @Test
    fun pair_409_は_PC_の_message_をそのまま失敗として返し保存しない() = runBlocking {
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setBody("""{"ok":false,"error":"device_limit_reached","message":"ペアリングできる端末は 5 台までです"}"""),
        )
        val payload = Protocol.PairingPayload(
            version = 1,
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            hosts = listOf("127.0.0.1", "127.0.0.2"),
            port = mockServer.port,
            pairToken = "pair-token-abc",
            certFingerprint = pcIdentity.fingerprint,
            relayUrl = null,
        )
        val result = pcClient.pair(payload)
        assertTrue(result.isFailure)
        assertEquals("ペアリングできる端末は 5 台までです", result.exceptionOrNull()?.message)
        assertTrue(!authStore.isPaired())
        // 別のホストへ再試行しない
        assertEquals(1, mockServer.requestCount)
    }

    @Test
    fun sendUrlToPc_sendsBearerTokenAndJson() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"url":"https://example.com/news"}"""),
        )

        val res = pcClient.sendUrlToPc("https://example.com/news")
        assertTrue(res.isSuccess)
        assertEquals("https://example.com/news", res.getOrThrow().url)

        val recorded = mockServer.takeRequest()
        assertEquals("/api/open-url", recorded.path)
        assertEquals("Bearer bearer-secret", recorded.getHeader("Authorization"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("https://example.com/news", body.getString("url"))
    }

    @Test
    fun uploadToPc_sendsRequiredHeadersAndBinaryBody() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"transferId":"tx-1","savedPath":"C:\\Users\\test\\photo.jpg"}"""),
        )

        val content = "binary-image-bytes".toByteArray(StandardCharsets.UTF_8)
        val res = pcClient.uploadToPc(
            transferId = "tx-1",
            fileName = "夏休み 写真.jpg",
            mimeType = "image/jpeg",
            kind = Protocol.TransferKind.PHOTO,
            size = content.size.toLong(),
            streamProvider = { ByteArrayInputStream(content) },
        )

        assertTrue(res.isSuccess)
        assertEquals("tx-1", res.getOrThrow().transferId)

        val recorded = mockServer.takeRequest()
        assertEquals("/api/upload", recorded.path)
        assertEquals("Bearer bearer-secret", recorded.getHeader("Authorization"))
        assertEquals("tx-1", recorded.getHeader("X-Transfer-Id"))
        assertEquals("photo", recorded.getHeader("X-Transfer-Kind"))
        assertEquals("image/jpeg", recorded.getHeader("X-Mime-Type"))
        assertEquals(content.size.toString(), recorded.getHeader("X-File-Size"))
        assertEquals("binary-image-bytes", recorded.body.readUtf8())
    }

    @Test
    fun phase2ClipboardAndRemoteInputRestFallback_sendExpectedPayloads() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )

        val clipText = "テストクリップボード"
        val clipHash = Protocol.sha256Hex(clipText)
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"hash":"$clipHash"}"""),
        )
        val textRes = pcClient.sendClipboardText(clipText, clipHash)
        assertTrue(textRes.isSuccess)
        assertEquals(clipHash, textRes.getOrThrow())

        val clipTextReq = mockServer.takeRequest()
        assertEquals("/api/clipboard", clipTextReq.path)
        assertEquals("Bearer bearer-secret", clipTextReq.getHeader("Authorization"))
        val clipTextBody = JSONObject(clipTextReq.body.readUtf8())
        assertEquals("text", clipTextBody.getString("kind"))
        assertEquals("android", clipTextBody.getString("origin"))
        assertEquals(clipText, clipTextBody.getString("text"))

        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val pngHash = Protocol.sha256Hex(fakePng)
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"hash":"$pngHash"}"""),
        )
        val imgRes = pcClient.sendClipboardImage(fakePng, pngHash)
        assertTrue(imgRes.isSuccess)
        val clipImgReq = mockServer.takeRequest()
        assertEquals("/api/clipboard", clipImgReq.path)
        assertEquals("image/png", clipImgReq.getHeader("Content-Type"))
        assertEquals(pngHash, clipImgReq.getHeader("X-Clipboard-Hash"))
        assertEquals("android", clipImgReq.getHeader("X-Clipboard-Origin"))

        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true}"""),
        )
        val remoteRes = pcClient.sendRemoteInput(Protocol.RemoteInputCommand.KeyPress("enter"))
        assertTrue(remoteRes.isSuccess)
        val remoteReq = mockServer.takeRequest()
        assertEquals("/api/remote-input", remoteReq.path)
        assertEquals("Bearer bearer-secret", remoteReq.getHeader("Authorization"))
        val remoteBody = JSONObject(remoteReq.body.readUtf8())
        assertEquals("key_press", remoteBody.getString("action"))
        assertEquals("enter", remoteBody.getString("key"))
    }

    @Test
    fun uploadBytes_setsScanRequestIdHeaderWhenProvided() = runBlocking {
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        mockServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"ok":true,"transferId":"tx-scan-1","savedPath":"C:\\scans\\doc.pdf"}"""),
        )

        val payload = "%PDF-1.4\n...".toByteArray(StandardCharsets.UTF_8)
        val res = pcClient.uploadBytes(
            bytes = payload,
            fileName = "20261202_090000_scan.pdf",
            mimeType = "application/pdf",
            kind = Protocol.TransferKind.FILE,
            transferId = "tx-scan-1",
            scanRequestId = "scan-req-999",
        )
        assertTrue(res.isSuccess)

        val recorded = mockServer.takeRequest()
        assertEquals("/api/upload", recorded.path)
        assertEquals("scan-req-999", recorded.getHeader(Protocol.HEADER_SCAN_REQUEST_ID))
        assertEquals("application/pdf", recorded.getHeader("X-Mime-Type"))
        assertEquals("file", recorded.getHeader("X-Transfer-Kind"))
    }

    @Test
    fun relayFallback_coalescesMouseMoveAndPromotesToDirect() = runBlocking<Unit> {
        val relayServer = MockWebServer()
        relayServer.start()
        val testToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val keys = RelayCrypto.deriveKeys(testToken)
        // モック PC 側の E2E セッション（Android からの HELLO に返信してハンドシェイクを完了させる）
        val pcCipher = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_PC,
        )

        val relayConnected = CompletableDeferred<Unit>()
        val relayClosedByPromotion = CompletableDeferred<Unit>()
        val mouseMovePayloads = CopyOnWriteArrayList<JSONObject>()
        var relayServerWs: WebSocket? = null

        relayServer.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        relayServerWs = webSocket
                        webSocket.send("""{"relay":"status","peerOnline":true}""")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val packet = bytes.toByteArray()
                        if (RelayCrypto.looksLikeHello(packet)) {
                            pcCipher.handleHello(packet).reply?.let { webSocket.send(it.toByteString()) }
                            return
                        }
                        val plain = pcCipher.decrypt(packet)
                        val frame = RelayCrypto.unpackFrame(plain)
                        if (frame.type == RelayCrypto.FRAME_WS_JSON) {
                            val json = JSONObject(String(frame.payload, StandardCharsets.UTF_8))
                            if (json.optString("type") == "hello") {
                                relayConnected.complete(Unit)
                            } else if (json.optString("type") == "remote_input" &&
                                json.optString("action") == "mouse_move"
                            ) {
                                mouseMovePayloads.add(json)
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        relayClosedByPromotion.complete(Unit)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        relayClosedByPromotion.complete(Unit)
                    }
                },
            ),
        )

        try {
            val relayUrl = relayServer.url("/").toString().trimEnd('/')
            authStore.savePairing(
                pcId = "pc-uuid",
                pcName = "WORK-PC",
                authToken = testToken,
                pcCertFingerprint = pcIdentity.fingerprint,
                hosts = emptyList(),
                pcPort = mockServer.port,
                relayUrl = relayUrl,
            )
            authStore.relayEnabled = true

            pcClient.start()
            withTimeout(5_000L) { relayConnected.await() }

            assertEquals(PcClient.ConnectionStatus.CONNECTED, pcClient.connectionState.value.status)
            assertEquals(Protocol.TransportType.RELAY, pcClient.connectionState.value.transport)
            assertTrue(pcClient.isRelayConnected())

            // 40ms 窓で連続 mouse_move が合算送信されること
            pcClient.sendRemoteInputAsync(Protocol.RemoteInputCommand.MouseMove(5, -3))
            pcClient.sendRemoteInputAsync(Protocol.RemoteInputCommand.MouseMove(7, 10))
            delay(150L)
            assertEquals(1, mouseMovePayloads.size)
            assertEquals(12, mouseMovePayloads[0].getInt("dx"))
            assertEquals(7, mouseMovePayloads[0].getInt("dy"))

            // 直結先が見つかったらヘルスプローブ成功後にリレーを閉じて昇格すること
            val directConnected = CompletableDeferred<Unit>()
            var directServerWs: WebSocket? = null
            mockServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            mockServer.enqueue(
                MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            directServerWs = webSocket
                            directConnected.complete(Unit)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
            )

            pcClient.onMdnsHostFound("127.0.0.1", mockServer.port, "pc-uuid")
            withTimeout(5_000L) { relayClosedByPromotion.await() }
            withTimeout(5_000L) { directConnected.await() }
            runCatching { directServerWs?.close(1000, "test_done") }
        } finally {
            pcClient.stop()
            runCatching { relayServerWs?.close(1000, "test_done") }
            runCatching { relayServer.shutdown() }
        }
    }

    /** 仮の Android の回線を Wi-Fi にする */
    private fun useWifiNetwork() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    /** 直結でつながった状態を作る。healthy=false にすると /api/health が応答しなくなる */
    private suspend fun connectDirect(healthy: AtomicBoolean, healthCalls: AtomicInteger) {
        // Robolectric の回線は既定でモバイル回線で、家庭内 LAN の判定はテストを動かす PC のネットワークに左右される。
        // そのままだと「モバイル回線なので直結を試さず中継へ」の判定に当たり、PC の環境しだいで落ちるので、Wi-Fi に固定する
        useWifiNetwork()
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/ws" && healthy.get() -> MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                )
                request.path == "/api/health" -> {
                    healthCalls.incrementAndGet()
                    if (healthy.get()) {
                        MockResponse().setBody("""{"ok":true}""")
                    } else {
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                }
                else -> MockResponse().setResponseCode(503)
            }
        }
        authStore.savePairing(
            pcId = "pc-uuid",
            pcName = "WORK-PC",
            authToken = "bearer-secret",
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"),
            pcPort = mockServer.port,
        )
        // 中継が使えると、テストを動かす PC に LAN の IP（192.168.x.x など）が無いときに直結を試さず飛ばすため、切っておく
        authStore.relayEnabled = false
        pcClient.start()
        withTimeout(10_000L) {
            pcClient.connectionState.first { it.status == PcClient.ConnectionStatus.CONNECTED }
        }
    }

    @Test
    fun ネットワークが変わって_PC_に届かなければ直結をすぐ切る() = runBlocking<Unit> {
        val healthy = AtomicBoolean(true)
        connectDirect(healthy, AtomicInteger())
        healthy.set(false)

        pcClient.onNetworkChanged()

        withTimeout(10_000L) {
            pcClient.connectionState.first { it.status != PcClient.ConnectionStatus.CONNECTED }
        }
    }

    @Test
    fun ネットワークが変わっても_PC_に届くなら直結を保つ() = runBlocking<Unit> {
        val healthCalls = AtomicInteger()
        connectDirect(AtomicBoolean(true), healthCalls)

        pcClient.onNetworkChanged()

        withTimeout(5_000L) { while (healthCalls.get() == 0) delay(20L) }
        delay(500L)
        assertEquals(PcClient.ConnectionStatus.CONNECTED, pcClient.connectionState.value.status)
    }

    @Test
    fun ping_は次に送るまでの時間を予告する() {
        val json = JSONObject(Protocol.buildPingJson(ts = 10L, nextPingInMs = 15_000L))
        assertEquals("ping", json.getString("type"))
        assertEquals(15_000L, json.getLong("nextPingInMs"))
        assertTrue(!JSONObject(Protocol.buildPingJson(ts = 10L)).has("nextPingInMs"))
    }
}
