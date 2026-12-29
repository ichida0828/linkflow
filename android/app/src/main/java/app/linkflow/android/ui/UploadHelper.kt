package app.linkflow.android.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import app.linkflow.android.data.PcClient
import app.linkflow.android.data.Protocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 共有インテント・写真タブの「PC へ送る」エリアから選んだファイルを PC へ送るための共通処理。
 */
internal data class ShareMeta(
    val fileName: String,
    val mimeType: String,
    val size: Long,
    val kind: Protocol.TransferKind,
)

internal data class UploadSummary(
    val total: Int,
    val okCount: Int,
    val lastError: String?,
    val firstFileName: String?,
)

/**
 * ほかのアプリから共有された URI を送ってよいか。
 * file:// や LinkFlow 自身のファイルは LinkFlow の権限で開けてしまうので、ほかのアプリの content:// だけを受け付ける。
 */
internal fun isShareableUri(context: Context, uri: Uri): Boolean {
    if (!uri.scheme.equals("content", ignoreCase = true)) return false
    // authority は「ユーザー番号@名前」の形もある
    val authority = uri.authority?.substringAfterLast('@')?.takeIf { it.isNotEmpty() } ?: return false
    return context.packageManager.resolveContentProvider(authority, 0)?.packageName != context.packageName
}

internal fun queryShareMeta(context: Context, uri: Uri, intentType: String?): ShareMeta {
    val contentResolver = context.contentResolver
    var displayName: String? = null
    var size = -1L
    runCatching {
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
            }
        }
    }

    val mime = contentResolver.getType(uri)
        ?: intentType?.takeIf { it != "*/*" }
        ?: "application/octet-stream"
    val resolvedName = displayName?.takeIf { it.isNotBlank() } ?: run {
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
        "shared_${System.currentTimeMillis()}.$ext"
    }

    val kind = when {
        resolvedName.endsWith(".apk", ignoreCase = true) ||
            mime == "application/vnd.android.package-archive" -> Protocol.TransferKind.APK
        mime.startsWith("image/", ignoreCase = true) -> Protocol.TransferKind.PHOTO
        else -> Protocol.TransferKind.FILE
    }

    return ShareMeta(
        fileName = resolvedName,
        mimeType = mime,
        size = size,
        kind = kind,
    )
}

/** 渡された URI を順に PC へ送信し、成功件数などをまとめて返す */
internal suspend fun uploadUrisToPc(
    context: Context,
    pcClient: PcClient,
    uris: List<Uri>,
    intentType: String?,
): UploadSummary = withContext(Dispatchers.IO) {
    var okCount = 0
    var lastErr: String? = null
    var firstName: String? = null
    for (uri in uris) {
        val meta = queryShareMeta(context, uri, intentType)
        if (firstName == null) firstName = meta.fileName
        val result = pcClient.uploadToPc(
            fileName = meta.fileName,
            mimeType = meta.mimeType,
            kind = meta.kind,
            size = meta.size,
            streamProvider = { context.contentResolver.openInputStream(uri) },
        )
        if (result.isSuccess) {
            okCount++
        } else {
            lastErr = result.exceptionOrNull()?.message
        }
    }
    UploadSummary(total = uris.size, okCount = okCount, lastError = lastErr, firstFileName = firstName)
}

internal fun extractFirstHttpUrl(text: String): String? {
    val match = Regex("""https?://\S+""").find(text)?.value ?: return null
    return Protocol.normalizeHttpUrl(match.trimEnd('.', ',', ')', ']', '"', '\''))
}
