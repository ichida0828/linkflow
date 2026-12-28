package app.linkflow.android.data

import android.content.Context
import org.json.JSONObject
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
import java.util.Base64

/** 外出先の通信の利用資格ヘッダー（docs/protocol.md 12 節）の作成 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EntitlementTest {

    private lateinit var store: AuthStore

    @Before
    fun setUp() {
        val prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("test_entitlement_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = AuthStore(prefs)
    }

    private fun decode(header: String): JSONObject =
        JSONObject(String(Base64.getUrlDecoder().decode(header), Charsets.UTF_8))

    @Test
    fun 資格が無ければヘッダーを付けない() {
        assertNull(Entitlement.headerValue(store, "app.linkflow", billingEnabled = true))
        assertNull(Entitlement.headerValue(store, "app.linkflow.android", billingEnabled = false))
    }

    @Test
    fun 購入のない版では資格なしの文に購入の話を出さない() {
        assertEquals(Entitlement.REQUIRED_MESSAGE, Entitlement.displayMessage(Entitlement.REQUIRED_MESSAGE, true))
        assertEquals("外出先の通信には無料コードが必要です", Entitlement.displayMessage(Entitlement.REQUIRED_MESSAGE, false))
        assertEquals("ほかのエラー", Entitlement.displayMessage("ほかのエラー", false))
        assertNull(Entitlement.displayMessage(null, false))
    }

    @Test
    fun 無料コードは_kind_code_と_deviceId_を含む() {
        store.freeCode = "ABCD-EFGH-IJKL-MNOP"
        val header = Entitlement.headerValue(store, "app.linkflow.android", billingEnabled = false)
        assertNotNull(header)
        val json = decode(header!!)
        assertEquals(1, json.getInt("v"))
        assertEquals("code", json.getString("kind"))
        assertEquals("ABCD-EFGH-IJKL-MNOP", json.getString("code"))
        assertEquals(store.getOrCreateDeviceId(), json.getString("deviceId"))
    }

    @Test
    fun 定期購入は_kind_play_とパッケージ名と商品IDとトークンを含む() {
        store.playPurchaseToken = "tok_123/+=abc"
        store.playSubscriptionActive = true
        val header = Entitlement.headerValue(store, "app.linkflow", billingEnabled = true)!!
        val json = decode(header)
        assertEquals("play", json.getString("kind"))
        assertEquals("app.linkflow", json.getString("packageName"))
        assertEquals("linkflow_cloud", json.getString("productId"))
        assertEquals("tok_123/+=abc", json.getString("purchaseToken"))
    }

    @Test
    fun ヘッダーは_base64url_でパディングも改行も含まない() {
        store.freeCode = "あいう-日本語コード?>>>"
        val header = Entitlement.headerValue(store, "x", billingEnabled = false)!!
        assertTrue(header.matches(Regex("^[A-Za-z0-9_-]+$")))
        assertFalse(header.contains("="))
        assertEquals("あいう-日本語コード?>>>", decode(header).getString("code"))
    }

    @Test
    fun 課金のない版では購入トークンがあっても使わない() {
        store.playPurchaseToken = "tok"
        store.freeCode = "CODE"
        val json = decode(Entitlement.headerValue(store, "app.linkflow.android", billingEnabled = false)!!)
        assertEquals("code", json.getString("kind"))
    }

    @Test
    fun 購入が無効と分かっていれば無料コードに切り替える() {
        store.playPurchaseToken = "tok"
        store.playSubscriptionActive = false
        assertNull(Entitlement.headerValue(store, "app.linkflow", billingEnabled = true))
        store.freeCode = "CODE"
        val json = decode(Entitlement.headerValue(store, "app.linkflow", billingEnabled = true)!!)
        assertEquals("code", json.getString("kind"))
    }

    @Test
    fun 購入と無料コードが両方あるときは購入を先に使う() {
        store.playPurchaseToken = "tok"
        store.freeCode = "CODE"
        val json = decode(Entitlement.headerValue(store, "app.linkflow", billingEnabled = true)!!)
        assertEquals("play", json.getString("kind"))
    }
}
