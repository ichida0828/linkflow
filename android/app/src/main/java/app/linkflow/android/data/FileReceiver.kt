package app.linkflow.android.data

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import app.linkflow.android.R
import java.io.File
import java.io.InputStream

/**
 * PC から受信した写真・ファイル・APK を保存し、受信通知を出すレシーバ。
 * Git 版は APK のインストール画面も開く。公開版はほかのファイルと同じく保存だけする。
 */
class FileReceiver(
    private val context: Context,
    /** 受け取った APK のインストール画面を開くか（公開版は false） */
    private val promptApkInstall: Boolean,
    /** 保存できたときの知らせ（「受け取る」画面の一覧に足すのに使う） */
    private val onSaved: (name: String, location: String, mimeType: String, kind: Protocol.TransferKind) -> Unit = { _, _, _, _ -> },
) {

    companion object {
        const val TRANSFER_CHANNEL_ID = "linkflow_transfer"
        private const val SUBFOLDER = "LinkFlow"
        private var notificationSeq = 2000

        const val APK_MIME_TYPE = "application/vnd.android.package-archive"

        /** 名前・MIME・種類のどれかが APK なら true（PC が普通のファイルとして送った APK も含む） */
        fun isApk(name: String, mimeType: String, kind: Protocol.TransferKind): Boolean =
            kind == Protocol.TransferKind.APK ||
                name.endsWith(".apk", ignoreCase = true) ||
                mimeType.equals(APK_MIME_TYPE, ignoreCase = true)

        /** 端末の「ダウンロード」の一覧を開く（APK を直接開けない版で、保存した場所を見せるのに使う） */
        fun downloadsIntent(): Intent =
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** cache/apks の下に置いた APK の、インストールの確認画面を開く */
        fun apkInstallIntent(context: Context, apk: File): Intent = apkInstallIntent(
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk),
        )

        private fun apkInstallIntent(contentUri: Uri): Intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun sanitizeFileName(raw: String, kind: Protocol.TransferKind): String {
            val baseName = raw.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[\\r\\n\\t\\u0000]"), "_")
                .trim()
            if (baseName.isNotEmpty() && baseName != "." && baseName != "..") {
                return baseName
            }
            val ts = System.currentTimeMillis()
            return when (kind) {
                Protocol.TransferKind.PHOTO -> "photo_$ts.jpg"
                Protocol.TransferKind.APK -> "app_$ts.apk"
                Protocol.TransferKind.FILE -> "file_$ts.bin"
            }
        }
    }

    fun ensureNotificationChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = manager.getNotificationChannel(TRANSFER_CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                TRANSFER_CHANNEL_ID,
                context.getString(R.string.notification_channel_transfer_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.notification_channel_transfer_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun receiveTransfer(
        transferId: String,
        rawFileName: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        inputStream: InputStream,
    ): Protocol.UploadResponse = TransferActivity.track {
        ensureNotificationChannel()
        val safeName = sanitizeFileName(rawFileName, kind)
        val resolvedMime = mimeType.ifBlank { defaultMimeFor(kind) }

        val savedPath = when (kind) {
            Protocol.TransferKind.PHOTO -> savePhoto(safeName, resolvedMime, inputStream)
            Protocol.TransferKind.FILE -> saveDownloadFile(safeName, resolvedMime, inputStream)
            Protocol.TransferKind.APK ->
                if (promptApkInstall) {
                    saveAndPromptApkInstall(safeName, inputStream)
                } else {
                    saveDownloadFile(safeName, resolvedMime, inputStream)
                }
        }

        runCatching { onSaved(safeName, savedPath, resolvedMime, kind) }

        Protocol.UploadResponse(
            ok = true,
            transferId = transferId,
            savedPath = savedPath,
        )
    }

    private fun savePhoto(fileName: String, mimeType: String, inputStream: InputStream): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$SUBFOLDER")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore への写真登録に失敗しました")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    inputStream.copyTo(out)
                } ?: throw IllegalStateException("写真の書き込みストリームを開けませんでした")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
            notifySaved("写真を受信しました", fileName, uri, mimeType)
            uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                SUBFOLDER,
            )
            dir.mkdirs()
            val target = uniqueFile(dir, fileName)
            target.outputStream().use { out -> inputStream.copyTo(out) }
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            notifySaved("写真を受信しました", fileName, null, mimeType)
            target.absolutePath
        }
    }

    private fun saveDownloadFile(fileName: String, mimeType: String, inputStream: InputStream): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore へのファイル登録に失敗しました")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    inputStream.copyTo(out)
                } ?: throw IllegalStateException("ファイルの書き込みストリームを開けませんでした")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
            notifySaved("ファイルを受信しました", fileName, uri, mimeType, openIntentOverride(fileName, mimeType))
            uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                SUBFOLDER,
            )
            dir.mkdirs()
            val target = uniqueFile(dir, fileName)
            target.outputStream().use { out -> inputStream.copyTo(out) }
            notifySaved("ファイルを受信しました", fileName, null, mimeType, openIntentOverride(fileName, mimeType))
            target.absolutePath
        }
    }

    /** インストール画面を開かない版では、APK の通知を押したら保存した場所を見せる */
    private fun openIntentOverride(fileName: String, mimeType: String): Intent? =
        if (!promptApkInstall && isApk(fileName, mimeType, Protocol.TransferKind.FILE)) downloadsIntent() else null

    private fun saveAndPromptApkInstall(fileName: String, inputStream: InputStream): String {
        val apkName = if (fileName.endsWith(".apk", ignoreCase = true)) fileName else "$fileName.apk"
        val apkDir = File(context.cacheDir, "apks").apply { mkdirs() }
        // キャッシュ肥大化を防ぐため過去の古い APK を掃除
        apkDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }

        val target = uniqueFile(apkDir, apkName)
        target.outputStream().use { out -> inputStream.copyTo(out) }

        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            target,
        )
        val installIntent = apkInstallIntent(contentUri)

        // バックグラウンド起動制限で弾かれた場合でもタップで即起動できるよう通知を発行する
        notifySaved(
            title = "APK を受信しました（タップしてインストール）",
            body = apkName,
            contentUri = contentUri,
            mimeType = APK_MIME_TYPE,
            explicitIntent = installIntent,
        )

        runCatching {
            context.startActivity(installIntent)
        }

        return target.absolutePath
    }

    private fun notifySaved(
        title: String,
        body: String,
        contentUri: Uri?,
        mimeType: String,
        explicitIntent: Intent? = null,
    ) {
        val intent = explicitIntent ?: contentUri?.let { uri ->
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val pendingIntent = intent?.let {
            PendingIntent.getActivity(
                context,
                notificationSeq,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val notification = NotificationCompat.Builder(context, TRANSFER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching {
            manager.notify(notificationSeq++, notification)
        }
    }

    private fun uniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIdx = fileName.lastIndexOf('.')
        val base = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
        val ext = if (dotIdx > 0) fileName.substring(dotIdx) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun defaultMimeFor(kind: Protocol.TransferKind): String = when (kind) {
        Protocol.TransferKind.PHOTO -> "image/jpeg"
        Protocol.TransferKind.APK -> APK_MIME_TYPE
        Protocol.TransferKind.FILE -> "application/octet-stream"
    }

}
