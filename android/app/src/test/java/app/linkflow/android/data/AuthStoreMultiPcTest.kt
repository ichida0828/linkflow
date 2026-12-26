package app.linkflow.android.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** スマホ 1 台 ⇄ 複数 PC：保存・移行・切り替え・トークン照合 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuthStoreMultiPcTest {

    private val prefsName = "test_auth_multi_pc_prefs"
    private val fpA = "AA".repeat(32)
    private val fpB = "BB".repeat(32)

    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    private lateinit var store: AuthStore

    @Before
    fun setUp() {
        prefs().edit().clear().commit()
        store = AuthStore(prefs())
    }

    private fun pairA() = store.savePairing(
        pcId = "pc-a", pcName = "PC-A", authToken = "token-aaaa-1111", pcCertFingerprint = fpA,
        hosts = listOf("192.168.1.10"), pcPort = 51820,
    )

    private fun pairB() = store.savePairing(
        pcId = "pc-b", pcName = "PC-B", authToken = "token-bbbb-2222", pcCertFingerprint = fpB,
        hosts = listOf("192.168.1.20"), pcPort = 51830,
    )

    @Test
    fun 保存データが変わったら_覚えていた一覧を使わず読み直す() {
        pairA()
        assertEquals("PC-A", store.getActivePc()?.pcName)
        // 別のインスタンスからの変更も、すぐ反映される
        val other = AuthStore(prefs())
        other.addOrPromoteHostFor("pc-a", "192.168.1.99")
        assertEquals("192.168.1.99", store.getLastHosts().first())
        other.clearPairing()
        assertNull(store.getActivePc())
    }

    @Test
    fun 旧単一形式から自動移行しペアリングを失わない() {
        // 旧バージョンが書いていたキーをそのまま置く（setUp で作った新形式の印は消しておく）
        prefs().edit()
            .remove("paired_pcs_json")
            .putString("pc_id", "legacy-pc")
            .putString("pc_name", "LEGACY-PC")
            .putString("auth_token", "legacy-token-xyz")
            .putString("pc_cert_fingerprint", fpA.lowercase())
            .putString("last_hosts", """["10.0.0.5","10.0.0.6"]""")
            .putInt("pc_port", 51999)
            .putString("manual_pc_ip", "10.0.0.5")
            .commit()

        val migrated = AuthStore(prefs())

        assertTrue(migrated.isPaired())
        assertEquals("legacy-pc", migrated.pcId)
        assertEquals("LEGACY-PC", migrated.pcName)
        assertEquals("legacy-token-xyz", migrated.authToken)
        assertEquals(fpA.lowercase(), migrated.pcCertFingerprint)
        assertEquals(listOf("10.0.0.5", "10.0.0.6"), migrated.getLastHosts())
        assertEquals(51999, migrated.pcPort)
        assertEquals("legacy-pc", migrated.activePcId)
        assertEquals(1, migrated.getPairedPcs().size)
        // PC 共通の設定は消えない
        assertEquals("10.0.0.5", migrated.manualPcIp)
        // 旧キーは片付けられ、2 回目以降は新形式だけを読む
        assertFalse(prefs().contains("auth_token"))
        assertFalse(prefs().contains("pc_id"))
        val again = AuthStore(prefs())
        assertEquals("legacy-token-xyz", again.authToken)
        assertEquals(1, again.getPairedPcs().size)
    }

    @Test
    fun 旧形式が無い新規インストールは未ペアリングで始まる() {
        assertFalse(store.isPaired())
        assertTrue(store.getPairedPcs().isEmpty())
        assertNull(store.activePcId)
        assertNull(store.authToken)
    }

    @Test
    fun 解除後に旧キーが無くても再移行しない() {
        pairA()
        store.clearPairing()
        val reopened = AuthStore(prefs())
        assertFalse(reopened.isPaired())
    }

    @Test
    fun 追加すると既存を残し新しい_PC_がアクティブになる() {
        pairA()
        pairB()
        assertEquals(listOf("pc-a", "pc-b"), store.getPairedPcs().map { it.pcId })
        assertEquals("pc-b", store.activePcId)
        assertEquals("PC-B", store.pcName)
        assertEquals("token-bbbb-2222", store.authToken)
        assertEquals(51830, store.pcPort)
        assertEquals(listOf("192.168.1.20"), store.getLastHosts())
    }

    @Test
    fun 同じ_pcId_のペアリングは上書きで台数は増えない() {
        pairA()
        store.savePairing(
            pcId = "pc-a", pcName = "PC-A2", authToken = "token-new", pcCertFingerprint = fpA,
            hosts = listOf("172.16.0.1"), pcPort = 51820,
        )
        assertEquals(1, store.getPairedPcs().size)
        assertEquals("token-new", store.authToken)
        assertEquals("PC-A2", store.pcName)
    }

    @Test
    fun アクティブ切り替えで各プロパティが切り替わる() {
        pairA()
        pairB()
        assertTrue(store.setActivePc("pc-a"))
        assertEquals("token-aaaa-1111", store.authToken)
        assertEquals(51820, store.pcPort)
        assertEquals(listOf("192.168.1.10"), store.getLastHosts())
        assertFalse(store.setActivePc("pc-unknown"))
        assertEquals("pc-a", store.activePcId)
    }

    @Test
    fun ホストとポートは_PC_ごとに別々に保存される() {
        pairA()
        pairB()
        store.addOrPromoteHostFor("pc-a", "192.168.1.99")
        store.setPcPortFor("pc-a", 52000)
        // アクティブ（B）には影響しない
        assertEquals(listOf("192.168.1.20"), store.getLastHosts())
        assertEquals(51830, store.pcPort)
        store.setActivePc("pc-a")
        assertEquals(listOf("192.168.1.99", "192.168.1.10"), store.getLastHosts())
        assertEquals(52000, store.pcPort)
        // アクティブへの書き込みはアクティブ PC だけに入る
        store.addOrPromoteHost("192.168.1.55")
        store.pcPort = 52001
        store.setActivePc("pc-b")
        assertEquals(listOf("192.168.1.20"), store.getLastHosts())
        assertEquals(51830, store.pcPort)
    }

    @Test
    fun 個別解除でアクティブを外すと残りの先頭に移る() {
        pairA()
        pairB()
        store.removePc("pc-b")
        assertEquals(listOf("pc-a"), store.getPairedPcs().map { it.pcId })
        assertEquals("pc-a", store.activePcId)
        assertTrue(store.isPaired())
        store.removePc("pc-a")
        assertFalse(store.isPaired())
        assertNull(store.activePcId)
    }

    @Test
    fun 非アクティブ_PC_の解除はアクティブを変えない() {
        pairA()
        pairB()
        store.removePc("pc-a")
        assertEquals("pc-b", store.activePcId)
    }

    @Test
    fun clearPairing_はすべての_PC_を消す() {
        pairA()
        pairB()
        store.clearPairing()
        assertTrue(store.getPairedPcs().isEmpty())
        assertFalse(store.isPaired())
        assertTrue(store.getPcTokens().isEmpty())
    }

    @Test
    fun トークン照合は一致する_PC_だけを返す() {
        pairA()
        pairB()
        assertEquals("pc-a", store.findPcByToken("token-aaaa-1111")?.pcId)
        assertEquals("pc-b", store.findPcByToken("  token-bbbb-2222 ")?.pcId)
        assertNull(store.findPcByToken("token-aaaa-1112"))
        assertNull(store.findPcByToken("token-aaaa"))
        assertNull(store.findPcByToken(""))
        assertEquals(mapOf("pc-a" to "token-aaaa-1111", "pc-b" to "token-bbbb-2222"), store.getPcTokens())
    }

    @Test
    fun matchPcByToken_は先頭以外の_PC_も照合できる() {
        val pcs = listOf(
            AuthStore.PairedPc("1", "one", "tok-1", fpA),
            AuthStore.PairedPc("2", "two", "tok-2", fpB),
            AuthStore.PairedPc("3", "three", "tok-3", fpB),
        )
        assertEquals("3", matchPcByToken(pcs, "tok-3")?.pcId)
        assertNull(matchPcByToken(pcs, "tok-4"))
        assertNull(matchPcByToken(emptyList(), "tok-1"))
    }

    @Test
    fun 利用資格の保存と読み出し() {
        assertNull(store.freeCode)
        assertNull(store.playPurchaseToken)
        assertNull(store.playSubscriptionActive)
        store.freeCode = "  ABCD-1234  "
        store.playPurchaseToken = "purchase-token"
        store.playSubscriptionActive = true
        val reopened = AuthStore(prefs())
        assertEquals("ABCD-1234", reopened.freeCode)
        assertEquals("purchase-token", reopened.playPurchaseToken)
        assertEquals(true, reopened.playSubscriptionActive)
        reopened.freeCode = "   "
        reopened.playSubscriptionActive = null
        assertNull(reopened.freeCode)
        assertNull(reopened.playSubscriptionActive)
    }
}
