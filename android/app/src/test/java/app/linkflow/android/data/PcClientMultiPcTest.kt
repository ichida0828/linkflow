package app.linkflow.android.data

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** PC の切り替え・非アクティブ PC の knock・利用資格（402）の扱い */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcClientMultiPcTest {

    private lateinit var authStore: AuthStore
    private lateinit var pcClient: PcClient
    private lateinit var relayServer: MockWebServer
    private var activePcChangedCount = 0
    private var entitlementHeader: String? = null
    private var officialRelay = true
    private val identity = TlsHelper.generateSelfSignedIdentity()

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("pc_client_multi_pc_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        authStore = AuthStore(prefs)
        relayServer = MockWebServer().apply { start() }
        activePcChangedCount = 0
        entitlementHeader = null
        officialRelay = true
        pcClient = PcClient(
            authStore = authStore,
            networkMonitor = NetworkMonitor(context),
            tlsIdentityProvider = { identity },
            entitlementHeaderProvider = { entitlementHeader },
            isOfficialRelay = { officialRelay },
            onActivePcChanged = { activePcChangedCount++ },
        )
    }

    @After
    fun tearDown() {
        pcClient.stop()
        relayServer.shutdown()
    }

    private fun pair(id: String, name: String, token: String, hosts: List<String>) =
        authStore.savePairing(
            pcId = id, pcName = name, authToken = token, pcCertFingerprint = "CC".repeat(32),
            hosts = hosts, pcPort = 51820,
        )

    @Test
    fun switchActivePc_は接続先を切り替えて通知する() {
        pair("pc-a", "PC-A", "tok-a", listOf("10.0.0.1"))
        pair("pc-b", "PC-B", "tok-b", listOf("10.0.0.2"))

        assertTrue(pcClient.switchActivePc("pc-a"))
        assertEquals("pc-a", authStore.activePcId)
        assertEquals("pc-a", pcClient.activePcId.value)
        assertEquals("tok-a", authStore.authToken)
        assertEquals(1, activePcChangedCount)

        // 同じ PC への切り替えは何もしない／未登録は失敗
        assertTrue(pcClient.switchActivePc("pc-a"))
        assertEquals(1, activePcChangedCount)
        assertFalse(pcClient.switchActivePc("pc-unknown"))
        assertEquals("pc-a", authStore.activePcId)
    }

    @Test
    fun 非アクティブ_PC_の_knock_はホスト情報の更新だけで接続先を奪わない() {
        pair("pc-a", "PC-A", "tok-a", listOf("10.0.0.1"))
        pair("pc-b", "PC-B", "tok-b", listOf("10.0.0.2"))
        // アクティブは pc-b。pc-a から knock が来る
        pcClient.onKnockReceived(listOf("192.168.0.77"), 51825, "192.168.0.77", fromPcId = "pc-a")

        assertEquals("pc-b", authStore.activePcId)
        assertEquals(listOf("10.0.0.2"), authStore.getLastHosts())
        assertEquals(51820, authStore.pcPort)
        val a = authStore.getPairedPcs().first { it.pcId == "pc-a" }
        assertEquals("192.168.0.77", a.hosts.first())
        assertEquals(51825, a.pcPort)
        assertEquals(0, activePcChangedCount)
    }

    @Test
    fun アクティブ_PC_の_knock_はアクティブのホストを更新する() {
        pair("pc-a", "PC-A", "tok-a", listOf("10.0.0.1"))
        pair("pc-b", "PC-B", "tok-b", listOf("10.0.0.2"))
        pcClient.onKnockReceived(listOf("172.16.0.5"), 51821, "172.16.0.5", fromPcId = "pc-b")
        assertEquals("172.16.0.5", authStore.getLastHosts().first())
        assertEquals(listOf("10.0.0.1"), authStore.getPairedPcs().first { it.pcId == "pc-a" }.hosts)
    }

    @Test
    fun 非アクティブ_PC_の_mDNS_発見もホスト情報だけを更新する() {
        pair("pc-a", "PC-A", "tok-a", listOf("10.0.0.1"))
        pair("pc-b", "PC-B", "tok-b", listOf("10.0.0.2"))
        pcClient.onMdnsHostFound("192.168.5.5", 51822, "pc-a")
        assertEquals("pc-b", authStore.activePcId)
        assertEquals(listOf("10.0.0.2"), authStore.getLastHosts())
        assertEquals("192.168.5.5", authStore.getPairedPcs().first { it.pcId == "pc-a" }.hosts.first())
    }

    @Test
    fun 個別解除でアクティブを外すと残りの_PC_へ移る() {
        pair("pc-a", "PC-A", "tok-a", listOf("10.0.0.1"))
        pair("pc-b", "PC-B", "tok-b", listOf("10.0.0.2"))
        pcClient.removePairedPc("pc-b")
        assertEquals("pc-a", authStore.activePcId)
        assertEquals("pc-a", pcClient.activePcId.value)
        assertEquals(1, activePcChangedCount)
        pcClient.removePairedPc("pc-a")
        assertNull(authStore.activePcId)
        assertNull(pcClient.activePcId.value)
    }

    @Test
    fun 中継が402を返したら利用資格の案内を出し短い間隔で再試行しない() = runBlocking {
        pair("pc-a", "PC-A", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", emptyList())
        authStore.relayUrl = relayServer.url("/").toString().trimEnd('/')
        entitlementHeader = "dummy-header-value"
        relayServer.enqueue(MockResponse().setResponseCode(402).setBody("""{"ok":false,"error":"entitlement required"}"""))
        relayServer.enqueue(MockResponse().setResponseCode(402).setBody("""{"ok":false,"error":"entitlement required"}"""))

        pcClient.start()
        withTimeout(10_000L) {
            while (pcClient.connectionState.value.lastError != Entitlement.REQUIRED_MESSAGE) delay(50L)
        }
        // ヘッダーが中継への接続に付いている
        val first = relayServer.takeRequest()
        assertEquals("dummy-header-value", first.getHeader(Entitlement.HEADER_NAME))
        assertNotNull(first.getHeader("Authorization"))
        assertEquals(1, relayServer.requestCount)

        // 通常の再接続の間隔（1〜数秒）を過ぎても、中継へ再接続しない
        delay(3_500L)
        assertEquals(1, relayServer.requestCount)
        assertEquals(Entitlement.REQUIRED_MESSAGE, pcClient.connectionState.value.lastError)

        // 無料コードの保存などで資格が変わったら、すぐ再接続を試す
        pcClient.onEntitlementChanged()
        withTimeout(10_000L) {
            while (relayServer.requestCount < 2) delay(50L)
        }
        assertEquals(2, relayServer.requestCount)
    }

    @Test
    fun 公式でない中継には利用資格を送らない() = runBlocking {
        pair("pc-a", "PC-A", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", emptyList())
        authStore.relayUrl = relayServer.url("/").toString().trimEnd('/')
        entitlementHeader = "dummy-header-value"
        officialRelay = false
        relayServer.enqueue(MockResponse().setResponseCode(402))

        pcClient.start()
        val first = relayServer.takeRequest(10, java.util.concurrent.TimeUnit.SECONDS)
        assertNotNull(first)
        assertNull(first!!.getHeader(Entitlement.HEADER_NAME))
    }
}
