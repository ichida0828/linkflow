package app.linkflow.android.service

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import app.linkflow.android.LinkFlowApp
import app.linkflow.android.data.LocalHttpServer
import app.linkflow.android.data.OtpExtractor

/**
 * 端末上の通知を監視し、PC へのミラーリング・OTP 抽出・RemoteInput 簡易返信を行うサービス。
 */
class LinkFlowNotificationListener : NotificationListenerService() {

    private data class PendingReply(
        val actionIntent: PendingIntent,
        val remoteInput: RemoteInput,
    )

    companion object {
        private const val MAX_PENDING_REPLIES = 30

        @Volatile
        var instance: LinkFlowNotificationListener? = null
            private set

        /**
         * システムの「通知へのアクセス」権限が付与されているか確認する。
         */
        fun isNotificationAccessEnabled(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    private val pendingReplies = LinkedHashMap<String, PendingReply>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        synchronized(pendingReplies) {
            pendingReplies.clear()
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        synchronized(pendingReplies) {
            pendingReplies.clear()
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val app = applicationContext as? LinkFlowApp ?: return

        // 自アプリの通知および常駐・進行中通知を除外
        if (sbn.packageName == packageName) return
        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        if (!app.authStore.notificationMirrorEnabled) return
        if (!app.authStore.isPaired()) return
        if (!app.authStore.isNotificationPackageAllowed(sbn.packageName)) return

        val extras = notification.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString().orEmpty().trim()

        if (title.isEmpty() && text.isEmpty()) return

        val appName = resolveAppName(sbn.packageName)
        val otpCode = OtpExtractor.extract(title, text)
        val replyAction = findReplyAction(notification)
        val key = sbn.key

        synchronized(pendingReplies) {
            pendingReplies.remove(key)
            if (replyAction != null) {
                pendingReplies[key] = replyAction
                while (pendingReplies.size > MAX_PENDING_REPLIES) {
                    val oldestKey = pendingReplies.entries.firstOrNull()?.key ?: break
                    pendingReplies.remove(oldestKey)
                }
            }
        }

        app.pcClient.sendNotificationPosted(
            key = key,
            packageName = sbn.packageName,
            appName = appName,
            title = title,
            text = text,
            otpCode = otpCode,
            canReply = replyAction != null,
            postedAt = sbn.postTime,
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        synchronized(pendingReplies) {
            pendingReplies.remove(sbn.key)
        }
        if (sbn.packageName == packageName) return

        val app = applicationContext as? LinkFlowApp ?: return
        if (!app.authStore.notificationMirrorEnabled || !app.authStore.isPaired()) return
        app.pcClient.sendNotificationRemoved(sbn.key)
    }

    /**
     * PC から指示された通知キーへ RemoteInput 簡易返信を実行する。
     */
    fun replyToNotification(key: String, text: String): LocalHttpServer.NotificationReplyOutcome {
        if (key.isBlank() || text.isBlank()) {
            return LocalHttpServer.NotificationReplyOutcome.FAILED
        }
        val pending = synchronized(pendingReplies) { pendingReplies[key] }
            ?: return LocalHttpServer.NotificationReplyOutcome.NOT_FOUND

        return runCatching {
            val fillInIntent = Intent()
            val results = Bundle().apply {
                putCharSequence(pending.remoteInput.resultKey, text)
            }
            RemoteInput.addResultsToIntent(arrayOf(pending.remoteInput), fillInIntent, results)
            pending.actionIntent.send(this, 0, fillInIntent)
            LocalHttpServer.NotificationReplyOutcome.SUCCESS
        }.getOrElse {
            LocalHttpServer.NotificationReplyOutcome.FAILED
        }
    }

    private fun findReplyAction(notification: Notification): PendingReply? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val actionIntent = action.actionIntent ?: continue
            val remoteInput = action.remoteInputs?.firstOrNull() ?: continue
            return PendingReply(actionIntent = actionIntent, remoteInput = remoteInput)
        }
        return null
    }

    private fun resolveAppName(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString().ifBlank { pkg }
    }.getOrDefault(pkg)
}
