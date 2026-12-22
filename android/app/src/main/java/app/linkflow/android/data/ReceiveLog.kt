package app.linkflow.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 「受け取る」画面に出す、PC から届いたものの控え（アプリが動いている間だけ覚える。保存形式は変えない）。
 * - 届いたファイル: [FileReceiver] が保存したあとに足す
 * - PC でコピーした文字: PC から届いたクリップボードの文字
 */
class ReceiveLog(private val nowProvider: () -> Long = { System.currentTimeMillis() }) {

    data class ReceivedFile(
        val id: String,
        val name: String,
        /** content:// の URI、または端末内のファイルのパス */
        val location: String,
        val mimeType: String,
        val kind: Protocol.TransferKind,
        val atMillis: Long,
    )

    data class PcClip(
        val text: String,
        /** 同期の重複判定に使うハッシュ（無ければ null） */
        val hash: String?,
        val atMillis: Long,
    )

    private val _files = MutableStateFlow<List<ReceivedFile>>(emptyList())

    /** 新しい順。多くなりすぎないよう [MAX_FILES] 件まで */
    val files: StateFlow<List<ReceivedFile>> = _files.asStateFlow()

    private val _clip = MutableStateFlow<PcClip?>(null)
    val clip: StateFlow<PcClip?> = _clip.asStateFlow()

    fun addFile(
        name: String,
        location: String,
        mimeType: String,
        kind: Protocol.TransferKind,
        id: String = "$name@$location",
    ) {
        val entry = ReceivedFile(id, name, location, mimeType, kind, nowProvider())
        _files.value = (listOf(entry) + _files.value.filterNot { it.id == id }).take(MAX_FILES)
    }

    fun setClip(text: String, hash: String?) {
        if (text.isBlank()) return
        _clip.value = PcClip(text, hash, nowProvider())
    }

    fun clear() {
        _files.value = emptyList()
        _clip.value = null
    }

    companion object {
        const val MAX_FILES = 30
    }
}

/** 「届いたファイル」の行のアイコンの種類 */
enum class ReceivedFileIcon { DOCUMENT, IMAGE, APK, OTHER }

/** ファイルの種類（名前と MIME）から、行のアイコンの種類を決める */
fun receivedFileIconFor(name: String, mimeType: String, kind: Protocol.TransferKind): ReceivedFileIcon = when {
    kind == Protocol.TransferKind.APK || name.endsWith(".apk", ignoreCase = true) -> ReceivedFileIcon.APK
    kind == Protocol.TransferKind.PHOTO || mimeType.startsWith("image/", ignoreCase = true) -> ReceivedFileIcon.IMAGE
    mimeType.startsWith("text/", ignoreCase = true) ||
        mimeType == "application/pdf" ||
        mimeType.contains("word") || mimeType.contains("presentation") || mimeType.contains("sheet") ||
        listOf(".pdf", ".doc", ".docx", ".ppt", ".pptx", ".xls", ".xlsx", ".txt", ".md", ".csv")
            .any { name.endsWith(it, ignoreCase = true) } -> ReceivedFileIcon.DOCUMENT
    else -> ReceivedFileIcon.OTHER
}
