package app.linkflow.android.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 中継のトンネルに WebRTC P2P を載せた経路の振り分けを、偽の実体（ネイティブなし）で確かめる。
 * - 中継が確立したら p2p_hello（0x20）を中継経由で送る
 * - P2P が開いたら内部多重化フレームは P2P へ。送れなくなったら中継で送り直す
 * - 0x20 は中継経由のものだけ受け付け、P2P 経由で届いたものは無視する
 */
class RelayClientP2pTest {

    private val authToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private lateinit var mockRelayServer: MockWebServer
    private lateinit var localIdentity: TlsHelper.DeviceTlsIdentity

    @Before
    fun setUp() {
        localIdentity = TlsHelper.generateSelfSignedIdentity()
        mockRelayServer = MockWebServer()
        mockRelayServer.start()
    }

    @After
    fun tearDown() {
        mockRelayServer.shutdown()
    }

    private class FakeHost(val events: P2pHostEvents) : P2pHost {
        @Volatile var offer: String? = null
        val sent = CopyOnWriteArrayList<ByteArray>()
        @Volatile var sendOk = true
        @Volatile var closed = false

        override fun acceptOffer(sdp: String) {
            offer = sdp
        }

        override fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int?) = Unit

        override fun send(data: ByteArray): Boolean {
            if (!sendOk) return false
            sent.add(data)
            return true
        }

        override fun bufferedAmount(): Long = 0L

        override fun close() {
            closed = true
        }
    }

    private suspend fun awaitUntil(message: String, condition: () -> Boolean) {
        withTimeout(5_000L) {
            while (!condition()) delay(10L)
        }
        assertTrue(message, condition())
    }

    @Test
    fun p2pが開いている間は中継でなくp2pへ送り_失敗したら中継で送り直す() = runBlocking {
        val keys = RelayCrypto.deriveKeys(authToken)
        val pcCipher = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_PC,
        )
        val serverWsRef = arrayOfNulls<WebSocket>(1)
        val pcReceivedJson = CopyOnWriteArrayList<String>()
        val pcReceivedSignals = CopyOnWriteArrayList<JSONObject>()

        mockRelayServer.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverWsRef[0] = webSocket
                        webSocket.send("""{"relay":"status","peerOnline":true}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text == "ping") webSocket.send("pong")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val packet = bytes.toByteArray()
                        if (RelayCrypto.looksLikeHello(packet)) {
                            pcCipher.handleHello(packet).reply?.let { webSocket.send(it.toByteString()) }
                            return
                        }
                        val frame = RelayCrypto.unpackFrame(pcCipher.decrypt(packet))
                        when (frame.type) {
                            RelayCrypto.FRAME_WS_JSON ->
                                pcReceivedJson.add(String(frame.payload, StandardCharsets.UTF_8))
                            RelayCrypto.FRAME_WEBRTC_SIGNAL ->
                                pcReceivedSignals.add(JSONObject(String(frame.payload, StandardCharsets.UTF_8)))
                        }
                    }
                },
            ),
        )

        val hosts = CopyOnWriteArrayList<FakeHost>()
        val androidJson = CopyOnWriteArrayList<String>()
        val p2pChanges = CopyOnWriteArrayList<Boolean>()
        val relayClient = RelayClient(
            relayUrl = mockRelayServer.url("/").toString().trimEnd('/'),
            authToken = authToken,
            tlsIdentityProvider = { localIdentity },
            localPortProvider = { 0 },
            onWsJsonReceived = { androidJson.add(it) },
            p2pHostFactory = { events -> FakeHost(events).also { hosts.add(it) } },
            onP2pOpenChanged = { p2pChanges.add(it) },
        )
        val loopJob = launch { relayClient.connectAndWait() }

        fun sendFromPc(type: Byte, payload: ByteArray) {
            val enc = pcCipher.encrypt(RelayCrypto.packFrame(type, payload))
            serverWsRef[0]!!.send(enc.toByteString(0, enc.size))
        }

        try {
            // 1. 中継が確立したら p2p_hello を中継経由で送る
            awaitUntil("p2p_hello が届く") { pcReceivedSignals.any { it.optString("t") == "p2p_hello" } }
            assertEquals(1, pcReceivedSignals.first { it.optString("t") == "p2p_hello" }.getInt("v"))
            assertFalse(relayClient.isP2pOpen())

            // 2. PC の offer（0x20、中継経由）で実体ができる
            sendFromPc(
                RelayCrypto.FRAME_WEBRTC_SIGNAL,
                JSONObject().put("t", "offer").put("sdp", "v=0 offer").toString().toByteArray(),
            )
            awaitUntil("実体ができる") { hosts.size == 1 && hosts[0].offer == "v=0 offer" }
            val host = hosts[0]
            // 実体が作る answer は中継経由で PC へ出る
            host.events.onSignal(P2pFraming.OutSignal.Answer("v=0 answer"))
            awaitUntil("answer が届く") { pcReceivedSignals.any { it.optString("t") == "answer" } }
            assertEquals("v=0 answer", pcReceivedSignals.first { it.optString("t") == "answer" }.getString("sdp"))

            // 3. 開通するまでは中継で送る
            assertTrue(relayClient.sendWsJson("""{"n":"before"}"""))
            awaitUntil("開通前は中継") { pcReceivedJson.contains("""{"n":"before"}""") }
            assertTrue(host.sent.isEmpty())

            // 4. 開通。以後は P2P へ送り、中継には出ない
            host.events.onOpen()
            assertTrue(relayClient.isP2pOpen())
            assertEquals(listOf(true), p2pChanges.toList())
            assertTrue(relayClient.sendWsJson("""{"n":"over-p2p"}"""))
            assertEquals(1, host.sent.size)
            val expectedFrame = RelayCrypto.packFrame(
                RelayCrypto.FRAME_WS_JSON,
                """{"n":"over-p2p"}""".toByteArray(StandardCharsets.UTF_8),
            )
            assertArrayEquals(byteArrayOf(P2pFraming.SEG_WHOLE) + expectedFrame, host.sent[0])
            delay(200L)
            assertFalse(pcReceivedJson.contains("""{"n":"over-p2p"}"""))

            // 5. P2P から届いたフレームは処理する。ただし 0x20 は無視する（先に 0x20、あとに JSON を流して順序を確かめる）
            val offerOverP2p = RelayCrypto.packFrame(
                RelayCrypto.FRAME_WEBRTC_SIGNAL,
                JSONObject().put("t", "offer").put("sdp", "v=0 evil").toString().toByteArray(),
            )
            host.events.onMessage(byteArrayOf(P2pFraming.SEG_WHOLE) + offerOverP2p)
            host.events.onMessage(
                byteArrayOf(P2pFraming.SEG_WHOLE) + RelayCrypto.packFrame(
                    RelayCrypto.FRAME_WS_JSON,
                    """{"from":"pc-p2p"}""".toByteArray(StandardCharsets.UTF_8),
                ),
            )
            awaitUntil("P2P 経由の JSON が届く") { androidJson.contains("""{"from":"pc-p2p"}""") }
            assertEquals(1, hosts.size)
            assertEquals("v=0 offer", host.offer)

            // 6. P2P の送信が失敗したら中継で送り直す。P2P は閉じて、相手へ close を知らせる
            host.sendOk = false
            assertTrue(relayClient.sendWsJson("""{"n":"fallback"}"""))
            awaitUntil("中継で送り直される") { pcReceivedJson.contains("""{"n":"fallback"}""") }
            assertFalse(relayClient.isP2pOpen())
            assertEquals(listOf(true, false), p2pChanges.toList())
            assertTrue(host.closed)
            awaitUntil("close が届く") { pcReceivedSignals.any { it.optString("t") == "close" } }
        } finally {
            runCatching { serverWsRef[0]?.close(1000, "test_done") }
            relayClient.close()
            loopJob.cancel()
            kotlinx.coroutines.withTimeoutOrNull(1_000L) { loopJob.join() }
        }
    }

    @Test
    fun p2pの実体を渡さなければp2p_helloは送らない() = runBlocking {
        val keys = RelayCrypto.deriveKeys(authToken)
        val pcCipher = RelayCrypto.RelaySession(
            helloMacKey = keys.helloMacKey,
            baseKey = keys.baseKey,
            localRole = RelayCrypto.ROLE_PC,
        )
        val signals = CopyOnWriteArrayList<Byte>()
        val received = CopyOnWriteArrayList<String>()
        val serverWsRef = arrayOfNulls<WebSocket>(1)
        mockRelayServer.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverWsRef[0] = webSocket
                        webSocket.send("""{"relay":"status","peerOnline":true}""")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val packet = bytes.toByteArray()
                        if (RelayCrypto.looksLikeHello(packet)) {
                            pcCipher.handleHello(packet).reply?.let { webSocket.send(it.toByteString()) }
                            return
                        }
                        val frame = RelayCrypto.unpackFrame(pcCipher.decrypt(packet))
                        if (frame.type == RelayCrypto.FRAME_WEBRTC_SIGNAL) signals.add(frame.type)
                        if (frame.type == RelayCrypto.FRAME_WS_JSON) {
                            received.add(String(frame.payload, StandardCharsets.UTF_8))
                        }
                    }
                },
            ),
        )
        val relayClient = RelayClient(
            relayUrl = mockRelayServer.url("/").toString().trimEnd('/'),
            authToken = authToken,
            tlsIdentityProvider = { localIdentity },
            localPortProvider = { 0 },
            onWsJsonReceived = {},
        )
        val loopJob = launch { relayClient.connectAndWait() }
        try {
            awaitUntil("接続できる") { relayClient.isPeerOnline() }
            assertTrue(relayClient.sendWsJson("""{"n":1}"""))
            awaitUntil("中継で届く") { received.contains("""{"n":1}""") }
            assertTrue(signals.isEmpty())
            assertFalse(relayClient.isP2pOpen())
        } finally {
            runCatching { serverWsRef[0]?.close(1000, "test_done") }
            relayClient.close()
            loopJob.cancel()
            kotlinx.coroutines.withTimeoutOrNull(1_000L) { loopJob.join() }
        }
    }
}
