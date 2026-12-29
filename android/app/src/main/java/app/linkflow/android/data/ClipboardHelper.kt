package app.linkflow.android.data

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * クリップボード双方向同期の無限ループ防止ガード。
 * 相手側から適用した内容と一致するローカル変化を 3 秒間無視する。
 */
class ClipboardLoopGuard(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
    /** 前回までに PC と同じだと分かっている内容のハッシュ（アプリが終了されても覚えておくため保存先から渡す） */
    initialSentHash: String? = null,
    /** lastSentHash が変わったときに保存先へ書き出す */
    private val onSentHashChanged: (String) -> Unit = {},
) {
    companion object {
        const val DEFAULT_COOLDOWN_MS = 3_000L
    }

    @Volatile
    private var lastAppliedHash: String? = null

    @Volatile
    private var lastAppliedAtMs: Long = 0L

    @Volatile
    private var lastSentHash: String? = initialSentHash?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun recordAppliedFromRemote(hash: String) {
        val normalized = hash.trim().lowercase()
        if (normalized.isEmpty()) return
        lastAppliedHash = normalized
        lastAppliedAtMs = timeProvider()
        // 受信した内容をそのまま自動再送しないよう lastSentHash にも保持
        updateSentHash(normalized)
    }

    private fun updateSentHash(normalized: String) {
        if (lastSentHash == normalized) return
        lastSentHash = normalized
        runCatching { onSentHashChanged(normalized) }
    }

    @Synchronized
    fun shouldIgnoreLocalChange(hash: String): Boolean {
        val normalized = hash.trim().lowercase()
        if (normalized.isEmpty()) return false
        val applied = lastAppliedHash ?: return false
        if (applied != normalized) return false
        val elapsed = timeProvider() - lastAppliedAtMs
        return elapsed in 0 until cooldownMs
    }

    @Synchronized
    fun shouldSuppressAutoSend(hash: String): Boolean {
        val normalized = hash.trim().lowercase()
        if (normalized.isEmpty()) return true
        if (shouldIgnoreLocalChange(normalized)) return true
        return lastSentHash == normalized
    }

    @Synchronized
    fun recordSent(hash: String) {
        val normalized = hash.trim().lowercase()
        if (normalized.isNotEmpty()) {
            updateSentHash(normalized)
        }
    }
}

/** 選んだ・共有した文字を送れるかの判定（純粋関数。テストする） */
object SelectedText {
    /** 空白だけ・上限（256KB）超えなら null。そうでなければそのまま（前後の空白も変えない）返す */
    fun usable(text: String?): String? {
        if (text.isNullOrBlank()) return null
        if (text.toByteArray(StandardCharsets.UTF_8).size > Protocol.MAX_CLIPBOARD_TEXT_BYTES) return null
        return text
    }
}

/**
 * Android クリップボードの読み取り・書き込み・PC との同期を担うヘルパー。
 */
class ClipboardHelper(
    private val context: Context,
    val loopGuard: ClipboardLoopGuard = ClipboardLoopGuard(),
) {
    companion object {
        /**
         * PC とそろっているコピーに付ける目印。LinkFlow キーボードはこれを見て送り返さない
         * （画像は PNG にし直すとハッシュが変わり、ハッシュの比較だけでは PC から来たものと分からないため）
         */
        const val EXTRA_SYNCED = "app.linkflow.clip.SYNCED"

        /** パスワードなどのコピーに元のアプリが付ける印（ClipDescription.EXTRA_IS_SENSITIVE。定数は API 33 から） */
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

        fun isSensitive(description: ClipDescription?): Boolean =
            description?.extras?.getBoolean(EXTRA_IS_SENSITIVE) == true

        fun markSynced(clip: ClipData): ClipData = clip.apply {
            description.extras = PersistableBundle(description.extras ?: PersistableBundle()).apply {
                putBoolean(EXTRA_SYNCED, true)
            }
        }
    }

    sealed interface ClipboardContent {
        val hash: String

        data class Text(
            val text: String,
            override val hash: String,
        ) : ClipboardContent

        data class ImagePng(
            val pngBytes: ByteArray,
            override val hash: String,
        ) : ClipboardContent
    }

    sealed interface SyncResult {
        data class SentText(val hash: String) : SyncResult
        data class SentImage(val hash: String) : SyncResult
        data object Empty : SyncResult
        data object IgnoredByLoopGuard : SyncResult
        data object SkippedSensitive : SyncResult
        data class Failed(val reason: String) : SyncResult
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun clipboardManager(): ClipboardManager =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /**
     * 現在の Android クリップボードからテキストまたは画像（PNG 変換）を読み取る。
     */
    fun readCurrentClipboard(): ClipboardContent? {
        val cm = clipboardManager()
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0)

        val uri = item.uri
        if (uri != null && isImageClip(clip, uri)) {
            val pngBytes = decodeUriToPngBytes(uri)
            if (pngBytes != null && pngBytes.isNotEmpty()) {
                return ClipboardContent.ImagePng(
                    pngBytes = pngBytes,
                    hash = Protocol.sha256Hex(pngBytes),
                )
            }
        }

        // URI だけのコピーは、中身を開かずに URI の文字として扱う（coerceToText は file:// も LinkFlow の権限で開いてしまう）
        val text = item.text?.toString()
            ?: runCatching {
                if (uri != null && uri.scheme != "content") uri.toString() else item.coerceToText(context)?.toString()
            }.getOrNull()
        val nonEmpty = text?.takeIf { it.isNotEmpty() } ?: return null
        val utf8Bytes = nonEmpty.toByteArray(StandardCharsets.UTF_8)
        if (utf8Bytes.size > Protocol.MAX_CLIPBOARD_TEXT_BYTES) {
            return null
        }
        return ClipboardContent.Text(
            text = nonEmpty,
            hash = Protocol.sha256Hex(utf8Bytes),
        )
    }

    /**
     * クリップボードを読み取り、必要に応じて PC へ送信する。
     * @param force true の場合は重複送信・クールダウン抑止と機密の印を無視して即時送信する（手動送信ボタン/タイル用）
     */
    suspend fun syncCurrentClipboardToPc(
        pcClient: PcClient,
        force: Boolean = false,
    ): SyncResult {
        // 自動のときは、機密の印が付いたコピーの中身を読まない
        val skip = !force && withContext(Dispatchers.Main) {
            isSensitive(clipboardManager().primaryClipDescription)
        }
        if (skip) return SyncResult.SkippedSensitive

        val content = withContext(Dispatchers.Main) {
            readCurrentClipboard()
        } ?: return SyncResult.Empty

        return sendContentToPc(pcClient, content, force)
    }

    /** 読み取り済みの内容を PC へ送る。[force] が false なら、PC と同じだと分かっている内容は送らない */
    suspend fun sendContentToPc(
        pcClient: PcClient,
        content: ClipboardContent,
        force: Boolean,
    ): SyncResult {
        if (!force && loopGuard.shouldSuppressAutoSend(content.hash)) {
            return SyncResult.IgnoredByLoopGuard
        }

        return when (content) {
            is ClipboardContent.Text -> {
                val res = pcClient.sendClipboardText(content.text, content.hash)
                if (res.isSuccess) {
                    loopGuard.recordSent(content.hash)
                    SyncResult.SentText(content.hash)
                } else {
                    SyncResult.Failed(res.exceptionOrNull()?.message ?: "テキスト送信に失敗しました")
                }
            }
            is ClipboardContent.ImagePng -> {
                val res = pcClient.sendClipboardImage(content.pngBytes, content.hash)
                if (res.isSuccess) {
                    loopGuard.recordSent(content.hash)
                    SyncResult.SentImage(content.hash)
                } else {
                    SyncResult.Failed(res.exceptionOrNull()?.message ?: "画像送信に失敗しました")
                }
            }
        }
    }

    /** キーボードから受け取った文字を送れる形にする。空・上限超えなら null */
    fun textContent(text: String): ClipboardContent.Text? =
        SelectedText.usable(text)?.let { ClipboardContent.Text(it, Protocol.sha256Hex(it)) }

    /** キーボードから受け取った画像ファイルの中身を PNG にする。画像として読めなければ null */
    fun imageContent(source: ByteArray): ClipboardContent.ImagePng? =
        decodeToPngBytes { ByteArrayInputStream(source) }
            ?.takeIf { it.isNotEmpty() }
            ?.let { ClipboardContent.ImagePng(it, Protocol.sha256Hex(it)) }

    /**
     * 利用者が選んだ・共有した文字を PC のクリップボードへ送る（手動の操作なので自動同期の設定は見ない）。
     * [alsoCopyToPhone] が true ならスマホのクリップボードにも入れる（文字を選んだときの「PC へコピー」用）。
     * 送れたら目印を記録し、あとで LinkFlow を開いたときに同じ文字を送り直さないようにする。
     */
    suspend fun sendTextToPc(
        pcClient: PcClient,
        text: String,
        alsoCopyToPhone: Boolean,
    ): SyncResult {
        val usable = SelectedText.usable(text) ?: return SyncResult.Empty
        val hash = Protocol.sha256Hex(usable)
        if (alsoCopyToPhone) {
            withContext(Dispatchers.Main) {
                clipboardManager().setPrimaryClip(markSynced(ClipData.newPlainText("LinkFlow", usable)))
            }
        }
        val res = pcClient.sendClipboardText(usable, hash)
        return if (res.isSuccess) {
            loopGuard.recordSent(hash)
            SyncResult.SentText(hash)
        } else {
            SyncResult.Failed(res.exceptionOrNull()?.message ?: "テキスト送信に失敗しました")
        }
    }

    /**
     * PC から受信したテキストを Android クリップボードへ書き込む。
     */
    fun applyRemoteText(text: String, hash: String? = null): String {
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        require(utf8.size <= Protocol.MAX_CLIPBOARD_TEXT_BYTES) { "クリップボードテキストが上限を超えています" }
        val effectiveHash = hash?.trim()?.lowercase()?.takeIf { Protocol.isValidFingerprint(it) }
            ?: Protocol.sha256Hex(utf8)

        loopGuard.recordAppliedFromRemote(effectiveHash)
        runOnMainThread {
            clipboardManager().setPrimaryClip(markSynced(ClipData.newPlainText("LinkFlow", text)))
        }
        return effectiveHash
    }

    /**
     * PC から受信した PNG 画像を cacheDir/clipboard/ に保存し、FileProvider URI としてクリップボードへ書き込む。
     */
    fun applyRemoteImage(pngBytes: ByteArray, hash: String? = null): String {
        require(pngBytes.isNotEmpty()) { "画像データが空です" }
        require(pngBytes.size <= Protocol.MAX_CLIPBOARD_IMAGE_BYTES) { "画像サイズが上限 (8MB) を超えています" }

        val effectiveHash = hash?.trim()?.lowercase()?.takeIf { Protocol.isValidFingerprint(it) }
            ?: Protocol.sha256Hex(pngBytes)

        val dir = File(context.cacheDir, "clipboard").apply { mkdirs() }
        // 古いキャッシュを削除し最新 5 件のみ残す
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach { it.delete() }

        val outFile = File(dir, "clip_${System.currentTimeMillis()}.png")
        outFile.outputStream().use { it.write(pngBytes) }

        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            outFile,
        )

        loopGuard.recordAppliedFromRemote(effectiveHash)
        runOnMainThread {
            clipboardManager().setPrimaryClip(
                markSynced(ClipData.newUri(context.contentResolver, "LinkFlow Image", contentUri)),
            )
        }
        return effectiveHash
    }

    private fun isImageClip(clip: ClipData, uri: Uri): Boolean {
        val resolvedMime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (resolvedMime?.startsWith("image/", ignoreCase = true) == true) return true
        val desc = clip.description
        for (i in 0 until desc.mimeTypeCount) {
            if (desc.getMimeType(i).startsWith("image/", ignoreCase = true)) return true
        }
        return false
    }

    private fun decodeUriToPngBytes(uri: Uri): ByteArray? =
        decodeToPngBytes { context.contentResolver.openInputStream(uri) }

    private fun decodeToPngBytes(open: () -> InputStream?): ByteArray? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val maxEdge = max(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (maxEdge > 0 && maxEdge / (sampleSize * 2) >= 2048) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        var bitmap = open()?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        try {
            var bytes = compressPng(bitmap)
            // 8MB 上限を超える場合は段階的に縮小して再エンコード
            while (bytes.size > Protocol.MAX_CLIPBOARD_IMAGE_BYTES && max(bitmap.width, bitmap.height) > 256) {
                val nextW = (bitmap.width * 0.75f).roundToInt().coerceAtLeast(1)
                val nextH = (bitmap.height * 0.75f).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(bitmap, nextW, nextH, true)
                if (scaled !== bitmap) bitmap.recycle()
                bitmap = scaled
                bytes = compressPng(bitmap)
            }
            bytes.takeIf { it.size <= Protocol.MAX_CLIPBOARD_IMAGE_BYTES }
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()

    private fun compressPng(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { baos ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
            baos.toByteArray()
        }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }
}
