package app.linkflow.android.billing

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.TrialReminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TrialReminderNotifierTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val day = TimeUnit.DAYS.toMillis(1)
    private val bought = 1_800_000_000_000L
    private var now = bought
    private lateinit var store: AuthStore
    private lateinit var notifier: TrialReminderNotifier

    @Before
    fun setUp() {
        store = AuthStore(context.getSharedPreferences("trial_test", Context.MODE_PRIVATE))
        notifier = TrialReminderNotifier(context, store, "https://play.google.com/store/account/subscriptions") { now }
    }

    private fun buy(period: String? = "P2M", willRenew: Boolean = true) {
        notifier.onLaunchPurchase(period, "¥200 / 月")
        notifier.onPurchased(bought, willRenew)
    }

    private fun shownCount() = shadowOf(manager).allNotifications.size

    @Test
    fun 三日前に通知を一回だけ出す() {
        buy()
        assertNull(notifier.check())
        assertEquals(0, shownCount())
        val end = store.playTrialEndsAtMs!!
        assertEquals(TrialReminder.remindAtMs(end), shadowOf(alarms).scheduledAlarms.single().triggerAtMs)

        now = end - 2 * day
        assertNull(notifier.check())
        assertEquals(1, shownCount())
        manager.cancelAll()
        // 起動のたびに状態を取り直しても、もう出さない
        notifier.onPurchased(bought, willRenew = true)
        notifier.check()
        assertEquals(0, shownCount())
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
    }

    @Test
    fun 解約した人には出さない() {
        buy()
        now = store.playTrialEndsAtMs!! - day
        notifier.onPurchased(bought, willRenew = false)
        assertNull(notifier.check())
        assertEquals(0, shownCount())
    }

    @Test
    fun 通知を出せないときはアプリの中で見るまで知らせる() {
        shadowOf(manager).setNotificationsEnabled(false)
        buy()
        now = store.playTrialEndsAtMs!! - day
        assertNotNull(notifier.check())
        assertNotNull(notifier.check())
        notifier.markShown()
        assertNull(notifier.check())
        assertEquals(0, shownCount())
    }

    @Test
    fun 無料期間のない購入と購入がなくなったときは知らせない() {
        buy(period = null)
        assertNull(store.playTrialEndsAtMs)
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())

        buy()
        notifier.check()
        assertEquals(1, shadowOf(alarms).scheduledAlarms.size)
        notifier.onNoPurchase()
        assertNull(store.playTrialEndsAtMs)
        assertTrue(shadowOf(alarms).scheduledAlarms.isEmpty())
    }
}
