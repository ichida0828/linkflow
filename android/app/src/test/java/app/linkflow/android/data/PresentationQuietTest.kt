package app.linkflow.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.CopyOnWriteArrayList

/** 発表モード中に PC の通知を止める知らせ（いつ始まり、いつ終わるか・PC へ届くか） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PresentationQuietTest {

    private val context = RuntimeEnvironment.getApplication()
    private val pcIdentity = TlsHelper.generateSelfSignedIdentity()
    private val androidIdentity = TlsHelper.generateSelfSignedIdentity()
    private val pcServer = MockWebServer()

    /** PC に届いた presentation_state の active */
    private val statesAtPc = CopyOnWriteArrayList<Boolean>()
    private val quietChanges = mutableListOf<Boolean>()
    private var overlayAllowed = true
    private lateinit var settings: PresentationSettings
    private lateinit var pcClient: PcClient
    private lateinit var controller: PresentationController

    @Before
    fun setUp() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        pcServer.useHttps(TlsHelper.createIdentitySslSocketFactory(pcIdentity), false)
        pcServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/ws") MockResponse().withWebSocketUpgrade(pcSocket()) else MockResponse().setBody("""{"ok":true}""")
        }
        pcServer.start()

        val prefs = context.getSharedPreferences("presentation_quiet_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val authStore = AuthStore(prefs)
        authStore.savePairing(
            pcId = "pc-uuid", pcName = "WORK-PC", authToken = "0123456789abcdef".repeat(4),
            pcCertFingerprint = pcIdentity.fingerprint,
            hosts = listOf("127.0.0.1"), pcPort = pcServer.port,
        )
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = NetworkMonitor(context),
            tlsIdentityProvider = { androidIdentity },
            portOverride = pcServer.port,
            presentationQuietResendMs = 200L,
        )
        settings = PresentationSettings(prefs)
        controller = PresentationController(
            pcClient = pcClient,
            settings = settings,
            isPaired = { true },
            tracker = LaserPointerTracker(context) { _, _ -> },
            backgroundUi = object : PresentationBackgroundUi {
                override fun canShow() = overlayAllowed
                override fun show() = true
                override fun hide() = Unit
            },
            onQuietChange = { quietChanges += it },
        )
    }

    @After
    fun tearDown() {
        pcClient.stop()
        runCatching { pcServer.shutdown() }
    }

    private fun pcSocket() = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val json = JSONObject(text)
            if (json.optString("type") == "presentation_state") statesAtPc += json.getBoolean("active")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private suspend fun awaitStates(done: (List<Boolean>) -> Boolean) =
        withTimeout(10_000L) { while (!done(statesAtPc)) delay(20L) }

    @Test
    fun 発表の画面を開くと止め_離れると戻す() {
        controller.setAppVisible(true)
        assertTrue(quietChanges.isEmpty())
        controller.setScreenOpen(true)
        controller.setScreenOpen(false)
        assertEquals(listOf(true, false), quietChanges)
    }

    @Test
    fun 別のアプリの上のボタンで操作している間も止めたままにする() {
        controller.setAppVisible(true)
        controller.setScreenOpen(true)
        // 裏に回る（MainActivity.onStop と同じ順番）
        assertTrue(controller.startBackground())
        controller.setAppVisible(false)
        assertEquals(listOf(true), quietChanges)
        // 戻る（MainActivity.onStart と同じ順番）
        controller.setAppVisible(true)
        controller.stopBackground()
        assertEquals(listOf(true), quietChanges)
    }

    @Test
    fun ボタンを出さずに別のアプリへ移ったときと_通知から終了したときは戻す() {
        controller.setAppVisible(true)
        controller.setScreenOpen(true)
        overlayAllowed = false
        controller.startBackground()
        controller.setAppVisible(false)
        assertEquals(listOf(true, false), quietChanges)

        controller.setAppVisible(true)
        overlayAllowed = true
        controller.startBackground()
        controller.setAppVisible(false)
        controller.stopBackground()
        assertEquals(listOf(true, false, true, false), quietChanges)
    }

    @Test
    fun 設定でオフにすると_発表中でもすぐ戻り_次からも止めない() {
        controller.setAppVisible(true)
        controller.setScreenOpen(true)
        controller.setQuietNotifications(false)
        assertEquals(listOf(true, false), quietChanges)
        controller.setScreenOpen(false)
        controller.setScreenOpen(true)
        assertEquals(listOf(true, false), quietChanges)
        assertEquals(false, settings.quietNotifications)
    }

    @Test
    fun PC_へ発表中を送り直し続け_終わったら終わりを送って止まる() = runBlocking<Unit> {
        pcClient.start()
        withTimeout(10_000L) {
            pcClient.connectionState.first { it.status == PcClient.ConnectionStatus.CONNECTED }
        }
        pcClient.setPresentationQuiet(true)
        awaitStates { it.size >= 3 }
        assertTrue(statesAtPc.all { it })
        pcClient.setPresentationQuiet(false)
        awaitStates { !it.last() }
        val count = statesAtPc.size
        delay(700L)
        assertEquals(count, statesAtPc.size)
    }

    @Test
    fun つながる前に発表を始めても_つながったら_PC_へ伝わる() = runBlocking<Unit> {
        pcClient.setPresentationQuiet(true)
        pcClient.start()
        awaitStates { it.isNotEmpty() }
        assertTrue(statesAtPc.first())
    }
}
