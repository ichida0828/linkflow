package app.linkflow.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 同じ Wi-Fi にいるのに中継・P2P のまま戻れない問題の確認（LAN の試し直し・送信中の待機・ノック） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReturnToLanTest {

    private val token = "0123456789abcdef".repeat(4)
    private val pcIdentity = TlsHelper.generateSelfSignedIdentity()
    private val androidIdentity = TlsHelper.generateSelfSignedIdentity()
    private val pcServer = MockWebServer()
    private val relayServer = MockWebServer()

    /** PC に LAN で届くか */
    private val lanReachable = AtomicBoolean(false)
    /** 直結の WebSocket で ping に返事をするか（false は、PC 側だけが切れた状態の代わり） */
    private val pcAnswers = AtomicBoolean(true)
    private val lanRetries = AtomicInteger()
    private val directSockets = AtomicInteger()
    private val requestIdAtPc = CompletableDeferred<String>()

    @Volatile
    private var relayPcSocket: WebSocket? = null
    private lateinit var pcCipher: RelayCrypto.RelaySession
    private lateinit var pcClient: PcClient

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)

        val keys = RelayCrypto.deriveKeys(token)
        pcCipher = RelayCrypto.RelaySession(keys.helloMacKey, keys.baseKey, RelayCrypto.ROLE_PC)
        pcServer.useHttps(TlsHelper.createIdentitySslSocketFactory(pcIdentity), false)
        pcServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                !lanReachable.get() -> MockResponse().setResponseCode(503)
                request.path == "/ws" -> MockResponse().withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            directSockets.incrementAndGet()
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (pcAnswers.get() && JSONObject(text).optString("type") == "ping") {
                                webSocket.send("""{"type":"pong","ts":1}""")
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                )
                else -> MockResponse().setBody("""{"ok":true}""")
            }
        }
        pcServer.start()
        relayServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().withWebSocketUpgrade(relayPeer())
        }
        relayServer.start()

        val prefs = context.getSharedPreferences("return_to_lan_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val authStore = AuthStore(prefs)
        authStore.savePairing(
            pcId = "pc-uuid", pcName = "WORK-PC", authToken = token, pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"), pcPort = pcServer.port,
            relayUrl = relayServer.url("/").toString().trimEnd('/'),
        )
        authStore.relayEnabled = true
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = NetworkMonitor(context),
            tlsIdentityProvider = { androidIdentity },
            portOverride = pcServer.port,
            lanRetryIntervalProvider = { lanRetries.incrementAndGet(); 200L },
        )
    }

    @After
    fun tearDown() {
        pcClient.stop()
        runCatching { relayPcSocket?.close(1000, "test_done") }
        runCatching { relayServer.shutdown() }
        runCatching { pcServer.shutdown() }
    }

    /** 中継の向こうの PC。HTTP の依頼を受けても、すぐには返事をしない */
    private fun relayPeer() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            relayPcSocket = webSocket
            webSocket.send("""{"relay":"status","peerOnline":true}""")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val packet = bytes.toByteArray()
            if (RelayCrypto.looksLikeHello(packet)) {
                pcCipher.handleHello(packet).reply?.let { webSocket.send(it.toByteString()) }
                return
            }
            val frame = RelayCrypto.unpackFrame(pcCipher.decrypt(packet))
            if (frame.type == RelayCrypto.FRAME_HTTP_REQ_START) {
                requestIdAtPc.complete(JSONObject(String(frame.payload, StandardCharsets.UTF_8)).getString("id"))
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private suspend fun awaitTransport(transport: Protocol.TransportType) = withTimeout(10_000L) {
        pcClient.connectionState.first {
            it.status == PcClient.ConnectionStatus.CONNECTED && it.transport == transport
        }
    }

    @Test
    fun PC_を見つける合図が無くても_中継の間に_LAN_を試し直して戻る() = runBlocking<Unit> {
        pcClient.start()
        awaitTransport(Protocol.TransportType.RELAY)
        lanReachable.set(true)
        awaitTransport(Protocol.TransportType.LAN)

        // LAN に戻ったら、試し直しは止まる
        delay(300L)
        val count = lanRetries.get()
        delay(700L)
        assertEquals(count, lanRetries.get())
    }

    @Test
    fun 送信中は中継を閉じず_終わってから_LAN_に戻る() = runBlocking<Unit> {
        pcClient.start()
        awaitTransport(Protocol.TransportType.RELAY)
        val sending = async { pcClient.sendUrlToPc("https://example.org") }
        val requestId = withTimeout(5_000L) { requestIdAtPc.await() }

        lanReachable.set(true)
        delay(1_500L)
        assertEquals(Protocol.TransportType.RELAY, pcClient.connectionState.value.transport)
        assertFalse(sending.isCompleted)

        val error = JSONObject().put("id", requestId).put("message", "テスト用").toString()
        relayPcSocket!!.send(
            pcCipher.encrypt(
                RelayCrypto.packFrame(RelayCrypto.FRAME_HTTP_ERR, error.toByteArray(StandardCharsets.UTF_8)),
            ).toByteString(),
        )
        awaitTransport(Protocol.TransportType.LAN)
        assertTrue(sending.await().isFailure)
    }

    @Test
    fun LAN_でつながっている間にノックが来ても_つなぎ直さない() = runBlocking<Unit> {
        lanReachable.set(true)
        pcClient.start()
        awaitTransport(Protocol.TransportType.LAN)

        pcClient.onKnockReceived(listOf("127.0.0.1"), pcServer.port, "127.0.0.1", fromPcId = "pc-uuid")

        delay(4_000L)
        assertEquals(1, directSockets.get())
        assertEquals(PcClient.ConnectionStatus.CONNECTED, pcClient.connectionState.value.status)
    }

    @Test
    fun LAN_の接続が_PC_側だけ切れていたら_ノックでつなぎ直す() = runBlocking<Unit> {
        lanReachable.set(true)
        pcAnswers.set(false)
        pcClient.start()
        awaitTransport(Protocol.TransportType.LAN)

        pcClient.onKnockReceived(listOf("127.0.0.1"), pcServer.port, "127.0.0.1", fromPcId = "pc-uuid")

        withTimeout(8_000L) { while (directSockets.get() < 2) delay(50L) }
        awaitTransport(Protocol.TransportType.LAN)
    }
}
