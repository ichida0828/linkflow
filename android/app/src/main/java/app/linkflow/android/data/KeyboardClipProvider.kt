package app.linkflow.android.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.os.BundleCompat
import app.linkflow.android.BuildConfig
import app.linkflow.android.LinkFlowApp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 「LinkFlow キーボード」から、スマホでコピーした文字・画像を受け取って PC へ送る窓口（docs/protocol.md 15 節）。
 *
 * - 同じ鍵で署名したアプリからの呼び出しだけを受け付ける（権限の宣言だけに頼ると、入れた順番で許可が付かないことがある）。
 * - 中身はパイプで受け取り、送り終わるまで返事をしない。待っている間は呼び出し元との接続が残るので、
 *   常駐サービスがオフでも途中で止められにくい。
 * - 送ってよいかは、ペアリングとクリップボード同期の設定（公開版は同意も）で決める。
 */
class KeyboardClipProvider : ContentProvider() {

    private val sendLock = Any()

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val context = context ?: return null
        val signature = context.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid())
        if (signature != PackageManager.SIGNATURE_MATCH) {
            throw SecurityException("LinkFlow キーボード以外からは使えません")
        }
        val app = context.applicationContext as? LinkFlowApp ?: return null
        // 窓口は Application.onCreate より先に開くので、準備が終わるまで待つ
        if (!app.awaitReady(READY_TIMEOUT_MS)) return result(STATE_FAILED)

        val state = KeyboardClip.state(
            paired = app.authStore.isPaired(),
            syncAllowed = app.authStore.canSyncClipboard(BuildConfig.STORE_EDITION),
        )
        return when (method) {
            METHOD_STATUS -> result(state)
            METHOD_SEND -> {
                val pipe = extras?.let {
                    BundleCompat.getParcelable(it, EXTRA_CONTENT, ParcelFileDescriptor::class.java)
                } ?: return result(STATE_FAILED)
                ParcelFileDescriptor.AutoCloseInputStream(pipe).use { input ->
                    if (state != STATE_READY) result(state) else result(send(app, arg, input))
                }
            }
            else -> null
        }
    }

    private fun send(app: LinkFlowApp, kind: String?, input: InputStream): String {
        val helper = app.clipboardHelper
        val content = when (kind) {
            KIND_TEXT -> KeyboardClip.readLimited(input, Protocol.MAX_CLIPBOARD_TEXT_BYTES)
                ?.let { helper.textContent(it.toString(Charsets.UTF_8)) }
            KIND_IMAGE -> KeyboardClip.readLimited(input, MAX_IMAGE_SOURCE_BYTES)
                ?.let { helper.imageContent(it) }
            else -> null
        } ?: return STATE_UNSUPPORTED

        // 同じコピーの知らせが続けて届いても、2 回目は送信済みと分かるように 1 件ずつ送る
        val sent = synchronized(sendLock) {
            runBlocking {
                withTimeoutOrNull(SEND_TIMEOUT_MS) { helper.sendContentToPc(app.pcClient, content, force = false) }
            }
        }
        return when (sent) {
            is ClipboardHelper.SyncResult.SentText,
            is ClipboardHelper.SyncResult.SentImage -> STATE_SENT
            ClipboardHelper.SyncResult.IgnoredByLoopGuard -> STATE_ALREADY_SYNCED
            else -> STATE_FAILED
        }
    }

    private fun result(state: String) = Bundle().apply { putString(EXTRA_STATE, state) }

    // 一覧の読み書きには使わない
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = 0

    companion object {
        const val METHOD_STATUS = "status"
        const val METHOD_SEND = "send"
        const val KIND_TEXT = "text"
        const val KIND_IMAGE = "image"
        const val EXTRA_CONTENT = "content"
        const val EXTRA_STATE = "state"

        const val STATE_READY = "ready"
        const val STATE_NOT_PAIRED = "not_paired"
        const val STATE_SYNC_OFF = "sync_off"
        const val STATE_SENT = "sent"
        const val STATE_ALREADY_SYNCED = "already_synced"
        const val STATE_UNSUPPORTED = "unsupported"
        const val STATE_FAILED = "failed"

        /** 元の画像ファイルの上限。PC へは PNG にして 8MB 以内に縮めて送る */
        private const val MAX_IMAGE_SOURCE_BYTES = 32 * 1024 * 1024
        private const val READY_TIMEOUT_MS = 10_000L
        private const val SEND_TIMEOUT_MS = 30_000L
    }
}

/** キーボードからの受け取りの判定（純粋関数。テストする） */
object KeyboardClip {
    fun state(paired: Boolean, syncAllowed: Boolean): String = when {
        !paired -> KeyboardClipProvider.STATE_NOT_PAIRED
        !syncAllowed -> KeyboardClipProvider.STATE_SYNC_OFF
        else -> KeyboardClipProvider.STATE_READY
    }

    /** [limit] バイトまで読む。超えたら途中で切らずに null（一部だけ送らない） */
    fun readLimited(input: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            if (out.size() + count > limit) return null
            out.write(buffer, 0, count)
        }
    }
}
