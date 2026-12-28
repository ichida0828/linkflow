package app.linkflow.android.data

import android.app.Application
import android.app.DownloadManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 受け取った APK の扱い。公開版は保存だけして、インストール画面を開かない。
 * Git 版の側は、FileProvider が Windows のパスを扱えずこの環境では動かせないので、ここでは確かめない。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileReceiverApkTest {

    private val app: Application = RuntimeEnvironment.getApplication()

    private fun receive(kind: Protocol.TransferKind): Protocol.UploadResponse =
        FileReceiver(app, promptApkInstall = false).receiveTransfer(
            transferId = "t1",
            rawFileName = "sample.apk",
            mimeType = FileReceiver.APK_MIME_TYPE,
            kind = kind,
            inputStream = ByteArray(16).inputStream(),
        )

    /** 出した通知を押したときに開くもの */
    private fun notificationIntent(): Intent {
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = shadowOf(manager).allNotifications.single()
        return shadowOf(notification.contentIntent).savedIntent
    }

    @Test
    fun 公開版は保存だけして_インストール画面を開かない() {
        for (kind in listOf(Protocol.TransferKind.APK, Protocol.TransferKind.FILE)) {
            (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancelAll()
            val response = receive(kind)
            assertTrue(response.ok)
            assertTrue(response.savedPath.orEmpty().startsWith("content://"))
            assertNull(shadowOf(app).nextStartedActivity)
            assertEquals(DownloadManager.ACTION_VIEW_DOWNLOADS, notificationIntent().action)
        }
    }

    @Test
    fun APKかどうかは名前とMIMEと種類で見分ける() {
        assertTrue(FileReceiver.isApk("A.APK", "application/octet-stream", Protocol.TransferKind.FILE))
        assertTrue(FileReceiver.isApk("a.bin", FileReceiver.APK_MIME_TYPE, Protocol.TransferKind.FILE))
        assertTrue(FileReceiver.isApk("a.bin", "", Protocol.TransferKind.APK))
        assertFalse(FileReceiver.isApk("a.zip", "application/zip", Protocol.TransferKind.FILE))
    }
}
