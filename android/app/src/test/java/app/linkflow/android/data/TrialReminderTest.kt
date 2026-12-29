package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

class TrialReminderTest {
    private val zone = ZoneId.of("Asia/Tokyo")
    private fun at(y: Int, m: Int, d: Int) = ZonedDateTime.of(y, m, d, 10, 0, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun 終わる日は購入日に期間を足した日() {
        assertEquals(at(2027, 3, 5), TrialReminder.endsAtMs(at(2027, 1, 5), "P2M", zone))
        // 2 月 31 日は無いので月末になる
        assertEquals(at(2027, 2, 28), TrialReminder.endsAtMs(at(2026, 12, 31), "P2M", zone))
        for (bad in listOf(null, "", "P0D", "2M")) assertNull(TrialReminder.endsAtMs(at(2027, 1, 5), bad, zone))
    }

    @Test
    fun 三日前から終わるまでの間に一回だけ知らせる() {
        val end = at(2027, 3, 5)
        val day = TimeUnit.DAYS.toMillis(1)
        assertFalse(TrialReminder.isDue(end - 4 * day, end, willRenew = true, shown = false))
        assertTrue(TrialReminder.isDue(end - 3 * day, end, willRenew = true, shown = false))
        assertTrue(TrialReminder.isDue(end - 1, end, willRenew = true, shown = false))
        assertFalse(TrialReminder.isDue(end, end, willRenew = true, shown = false))
        assertFalse(TrialReminder.isDue(end - day, end, willRenew = true, shown = true))
        // 解約済み・無料期間なし
        assertFalse(TrialReminder.isDue(end - day, end, willRenew = false, shown = false))
        assertFalse(TrialReminder.isDue(end - day, null, willRenew = true, shown = false))
    }

    @Test
    fun お知らせに価格と解約を書き_日付は書かない() {
        assertEquals(
            "このあと ¥200 / 月 が自動で請求されます。続けないときは、「購入の管理」から早めに解約してください。",
            TrialReminder.body("¥200 / 月"),
        )
        assertEquals("このあと ¥1,200 / 年 が請求されます", TrialReminder.shortBody("¥1,200 / 年"))
        assertTrue(TrialReminder.body(null).startsWith("このあと料金が自動で"))
    }
}
