package app.linkflow.android.service

import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationMirrorFilterTest {

    private fun baseNormalInput(
        packageName: String = "com.example.chat",
        flags: Int = 0,
        category: String? = Notification.CATEGORY_MESSAGE,
        template: String? = null,
        hasMediaSession: Boolean = false,
        rankingImportance: Int? = NotificationManager.IMPORTANCE_HIGH,
        isAmbient: Boolean = false,
        channelImportance: Int? = NotificationManager.IMPORTANCE_HIGH,
        channelHasSound: Boolean? = true,
        channelVibrates: Boolean? = true,
        @Suppress("DEPRECATION")
        legacyPriority: Int = Notification.PRIORITY_DEFAULT,
    ): NotificationFilterInput = NotificationFilterInput(
        packageName = packageName,
        selfPackageName = "app.linkflow.android",
        flags = flags,
        category = category,
        template = template,
        hasMediaSession = hasMediaSession,
        rankingImportance = rankingImportance,
        isAmbient = isAmbient,
        channelImportance = channelImportance,
        channelHasSound = channelHasSound,
        channelVibrates = channelVibrates,
        legacyPriority = legacyPriority,
    )

    @Test
    fun 通常通知は除外されない() {
        assertFalse(NotificationMirrorFilter.shouldExclude(baseNormalInput()))
        assertFalse(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(rankingImportance = NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    @Test
    fun 音のみまたはバイブのみの通常通知は除外されない() {
        assertFalse(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(channelHasSound = true, channelVibrates = false),
            ),
        )
        assertFalse(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(channelHasSound = false, channelVibrates = true),
            ),
        )
    }

    @Test
    fun 音楽動画のバックグラウンド再生通知は一時停止中を含め各シグナルで除外される() {
        // MediaSession あり（一時停止で FLAG_ONGOING_EVENT が外れていても除外）
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(flags = 0, hasMediaSession = true),
            ),
        )
        // CATEGORY_TRANSPORT
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(flags = 0, category = Notification.CATEGORY_TRANSPORT),
            ),
        )
        // 各 MediaStyle テンプレート
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(flags = 0, template = "android.app.Notification\$MediaStyle"),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(
                    flags = 0,
                    template = "android.app.Notification\$DecoratedMediaCustomViewStyle",
                ),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(
                    flags = 0,
                    template = "androidx.media3.session.MediaStyleNotificationHelper\$MediaStyle",
                ),
            ),
        )
        // Foreground Service 通知
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(flags = Notification.FLAG_FOREGROUND_SERVICE),
            ),
        )
    }

    @Test
    fun サイレント通知は各シグナルで除外される() {
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(rankingImportance = NotificationManager.IMPORTANCE_LOW),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(rankingImportance = NotificationManager.IMPORTANCE_MIN),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(rankingImportance = NotificationManager.IMPORTANCE_NONE),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(isAmbient = true),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(
                    rankingImportance = NotificationManager.IMPORTANCE_DEFAULT,
                    channelImportance = NotificationManager.IMPORTANCE_LOW,
                ),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(channelHasSound = false, channelVibrates = false),
            ),
        )
        @Suppress("DEPRECATION")
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(
                    rankingImportance = null,
                    channelImportance = null,
                    channelHasSound = null,
                    channelVibrates = null,
                    legacyPriority = Notification.PRIORITY_LOW,
                ),
            ),
        )
        @Suppress("DEPRECATION")
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(
                    rankingImportance = null,
                    channelImportance = null,
                    channelHasSound = null,
                    channelVibrates = null,
                    legacyPriority = Notification.PRIORITY_MIN,
                ),
            ),
        )
    }

    @Test
    fun IMPORTANCE_UNSPECIFIEDはサイレント誤判定されない() {
        @Suppress("DEPRECATION")
        assertFalse(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(
                    rankingImportance = NotificationManager.IMPORTANCE_UNSPECIFIED,
                    channelImportance = NotificationManager.IMPORTANCE_UNSPECIFIED,
                    channelHasSound = null,
                    channelVibrates = null,
                    legacyPriority = Notification.PRIORITY_DEFAULT,
                ),
            ),
        )
    }

    @Test
    fun 自アプリや進行中やグループ要約は従来どおり除外される() {
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(packageName = "app.linkflow.android"),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(flags = Notification.FLAG_ONGOING_EVENT),
            ),
        )
        assertTrue(
            NotificationMirrorFilter.shouldExclude(
                baseNormalInput(flags = Notification.FLAG_GROUP_SUMMARY),
            ),
        )
    }
}
