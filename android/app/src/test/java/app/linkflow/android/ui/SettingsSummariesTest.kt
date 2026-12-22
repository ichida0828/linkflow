package app.linkflow.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSummariesTest {

    @Test
    fun `通知の許可が無いときは、オンと出さない`() {
        for (allowlist in listOf(true, false)) {
            val text = notificationSummary(
                mirrorEnabled = true,
                hasNotificationAccess = false,
                allowlistMode = allowlist,
                allowedCount = 3,
            )
            assertFalse(text.contains("オン"))
            assertTrue(text.contains("許可"))
        }
    }

    @Test
    fun `通知の許可があれば、転送の範囲を出す`() {
        assertEquals("オン・すべてのアプリ", notificationSummary(true, true, false, 0))
        assertEquals("オン・選んだアプリ 3 件", notificationSummary(true, true, true, 3))
    }

    @Test
    fun `通知の転送を切っているときは、許可に関係なくオフ`() {
        assertEquals("オフ", notificationSummary(false, true, false, 0))
        assertEquals("オフ", notificationSummary(false, false, false, 0))
    }

    @Test
    fun `購入の無い版では、購入が必要とは書かない`() {
        assertFalse(cloudAccessDescription(billingEnabled = false).contains("購入"))
        assertFalse(cloudAccessSummary(billingEnabled = false, subscriptionActive = false, hasFreeCode = false).contains("購入"))
        assertTrue(cloudAccessDescription(billingEnabled = true).contains("定期購入"))
    }

    @Test
    fun `外出先の通信は、購入と無料コードの状態を出す`() {
        assertEquals("定期購入中", cloudAccessSummary(true, true, true))
        assertEquals("無料コード入力済み", cloudAccessSummary(true, false, true))
        assertEquals("無料コード入力済み", cloudAccessSummary(false, false, true))
    }
}
