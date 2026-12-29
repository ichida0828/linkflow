package app.linkflow.android.billing

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.R
import app.linkflow.android.data.AuthStore
import app.linkflow.android.data.TrialReminder
import app.linkflow.android.ui.MainActivity

/** 無料期間が終わる前に 1 回だけ知らせる。通知を出せないスマホでは、アプリの中で知らせる */
internal class TrialReminderNotifier(
    private val context: Context,
    private val authStore: AuthStore,
    private val manageUrl: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** 購入画面を開く直前に、選んだ無料期間（なければ null）と、そのあとの価格を覚える */
    fun onLaunchPurchase(trialPeriod: String?, price: String?) {
        authStore.playTrialPeriod = trialPeriod
        authStore.playTrialPrice = price
    }

    @Synchronized
    fun onPurchased(purchaseTimeMs: Long, willRenew: Boolean) {
        authStore.playTrialPeriod?.let { period ->
            authStore.playTrialEndsAtMs = TrialReminder.endsAtMs(purchaseTimeMs, period)
            authStore.playTrialReminderShown = false
            authStore.playTrialPeriod = null
        }
        authStore.playTrialWillRenew = willRenew
    }

    @Synchronized
    fun onNoPurchase() {
        authStore.playTrialEndsAtMs = null
        schedule()
    }

    /** 知らせる日に起こしてもらう。再起動で消えるので、アプリが動き出すたびに入れ直す */
    @Synchronized
    fun schedule() {
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            Intent(context, TrialReminderReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val at = authStore.playTrialEndsAtMs?.let(TrialReminder::remindAtMs)
        if (at != null && at > now() && !authStore.playTrialReminderShown) {
            alarms.set(AlarmManager.RTC_WAKEUP, at, intent)
        } else {
            alarms.cancel(intent)
        }
    }

    /** 知らせる時期なら通知を出す。通知を出せないときは、アプリの中で出す文を返す */
    @Synchronized
    fun check(): String? {
        schedule()
        val endsAt = authStore.playTrialEndsAtMs
        val due = TrialReminder.isDue(now(), endsAt, authStore.playTrialWillRenew, authStore.playTrialReminderShown)
        if (!due) return null
        val price = authStore.playTrialPrice
        if (!canNotify()) return TrialReminder.shortBody(price)
        notify(TrialReminder.body(price))
        authStore.playTrialReminderShown = true
        return null
    }

    fun markShown() {
        authStore.playTrialReminderShown = true
    }

    private fun canNotify(): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "定期購入のお知らせ", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "無料期間が終わる前に知らせます"
                },
            )
        }
        return manager.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun notify(body: String) {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(context, NOTIFICATION_ID, Intent(context, MainActivity::class.java), flags)
        val manage = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID + 1,
            Intent(Intent.ACTION_VIEW, Uri.parse(manageUrl)),
            flags,
        )
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(TrialReminder.TITLE)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(open)
                .addAction(0, "購入の管理", manage)
                .build(),
        )
    }

    companion object {
        const val CHANNEL_ID = "subscription"
        const val NOTIFICATION_ID = 4201
    }
}

/** 知らせる日に起こされる。もう解約した人に出さないよう、購入の状態を取り直してから判断する */
class TrialReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val billing = (context.applicationContext as? LinkFlowApp)?.billing as? PlayBillingGateway ?: return
        val pending = goAsync()
        billing.refresh()
        // Play につながらなくても、最後に分かっている状態で知らせる
        Handler(Looper.getMainLooper()).postDelayed({
            billing.checkTrialReminder()
            pending.finish()
        }, REFRESH_WAIT_MS)
    }

    private companion object {
        const val REFRESH_WAIT_MS = 8_000L
    }
}
