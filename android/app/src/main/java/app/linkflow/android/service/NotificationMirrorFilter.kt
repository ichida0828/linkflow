package app.linkflow.android.service

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * 通知ミラーリング除外判定に必要な通知メタデータ。
 * StatusBarNotification と NotificationListenerService.Ranking に依存しない純粋値として切り出し、
 * 単体テストで Android フレームワークのモックなしに検証できるようにする。
 */
internal data class NotificationFilterInput(
    val packageName: String,
    val selfPackageName: String,
    val flags: Int,
    val category: String?,
    val template: String?,
    val hasMediaSession: Boolean,
    val rankingImportance: Int? = null,
    val isAmbient: Boolean = false,
    val channelImportance: Int? = null,
    val channelHasSound: Boolean? = null,
    val channelVibrates: Boolean? = null,
    @Suppress("DEPRECATION")
    val legacyPriority: Int = Notification.PRIORITY_DEFAULT,
)

/**
 * 自アプリ・進行中・グループ要約・メディア再生・サイレント通知を判定して除外するフィルタ。
 */
internal object NotificationMirrorFilter {

    fun shouldExclude(input: NotificationFilterInput): Boolean =
        isSelfOrOngoingOrSummary(input) ||
            isMediaPlaybackNotification(input) ||
            isSilentNotification(input)

    fun isSelfOrOngoingOrSummary(input: NotificationFilterInput): Boolean {
        if (input.packageName == input.selfPackageName) return true
        if ((input.flags and Notification.FLAG_ONGOING_EVENT) != 0) return true
        if ((input.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return true
        if ((input.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true
        return false
    }

    fun isMediaPlaybackNotification(input: NotificationFilterInput): Boolean {
        if (input.hasMediaSession) return true
        if (input.category == Notification.CATEGORY_TRANSPORT) return true
        val template = input.template
        if (!template.isNullOrBlank() &&
            (
                template.contains("MediaStyle", ignoreCase = true) ||
                    template.contains("DecoratedMediaCustomViewStyle", ignoreCase = true)
                )
        ) {
            return true
        }
        return false
    }

    fun isSilentNotification(input: NotificationFilterInput): Boolean {
        if (input.isAmbient) return true

        val rImp = input.rankingImportance
        if (rImp != null &&
            rImp != NotificationManager.IMPORTANCE_UNSPECIFIED &&
            rImp <= NotificationManager.IMPORTANCE_LOW
        ) {
            return true
        }

        val cImp = input.channelImportance
        if (cImp != null &&
            cImp != NotificationManager.IMPORTANCE_UNSPECIFIED &&
            cImp <= NotificationManager.IMPORTANCE_LOW
        ) {
            return true
        }

        if (input.channelHasSound == false && input.channelVibrates == false) {
            return true
        }

        @Suppress("DEPRECATION")
        if (rImp == null && cImp == null && input.legacyPriority <= Notification.PRIORITY_LOW) {
            return true
        }

        return false
    }

    fun fromStatusBarNotification(
        sbn: StatusBarNotification,
        selfPackageName: String,
        ranking: NotificationListenerService.Ranking?,
    ): NotificationFilterInput {
        val notification = sbn.notification
        val extras = notification.extras ?: Bundle.EMPTY
        val hasMediaSession = extras.containsKey(Notification.EXTRA_MEDIA_SESSION) &&
            @Suppress("DEPRECATION")
            runCatching { extras.get(Notification.EXTRA_MEDIA_SESSION) != null }.getOrDefault(true)
        val template = extras.getString(Notification.EXTRA_TEMPLATE)
        val channel = ranking?.channel
        val isAmbient = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ranking?.isAmbient == true
        } else {
            false
        }
        @Suppress("DEPRECATION")
        val legacyPriority = notification.priority

        return NotificationFilterInput(
            packageName = sbn.packageName.orEmpty(),
            selfPackageName = selfPackageName,
            flags = notification.flags,
            category = notification.category,
            template = template,
            hasMediaSession = hasMediaSession,
            rankingImportance = ranking?.importance,
            isAmbient = isAmbient,
            channelImportance = channel?.importance,
            channelHasSound = channel?.let { it.sound != null },
            channelVibrates = channel?.shouldVibrate(),
            legacyPriority = legacyPriority,
        )
    }
}
