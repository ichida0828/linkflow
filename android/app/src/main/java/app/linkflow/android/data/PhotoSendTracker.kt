package app.linkflow.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 「送る」画面の写真ごとの送信の状態（順番待ち・送信中・送った・失敗）を覚え、1 枚ずつ順に送る。
 * 送信中・順番待ちの写真は [cancel] でその 1 枚だけ止められる（ほかの写真の送信は続く）。
 * 画面を離れても送信が続くよう、アプリ全体の [scope] で動かす。
 */
class PhotoSendTracker(private val scope: CoroutineScope) {

    enum class State { QUEUED, SENDING, SENT, FAILED }

    data class Status(
        val state: State,
        /** 送信中の進み具合 0〜1。全体の大きさが分からないときは null */
        val progress: Float? = null,
        /** 失敗したときの理由 */
        val error: String? = null,
    )

    private val _statuses = MutableStateFlow<Map<String, Status>>(emptyMap())
    val statuses: StateFlow<Map<String, Status>> = _statuses.asStateFlow()

    private val jobs = HashMap<String, Job>()
    private val lock = Any()

    // 1 枚ずつ順に送る（同時に何枚も送って回線を取り合わない）
    private val sendMutex = Mutex()

    /**
     * [key] の写真を送る順番に入れる。すでに順番待ち・送信中なら何もしない。
     * [upload] は進み具合を [onProgress] へ知らせながら送り、結果を返す。
     */
    fun enqueue(
        key: String,
        upload: suspend (onProgress: (Float?) -> Unit) -> Result<*>,
    ) {
        synchronized(lock) {
            val current = _statuses.value[key]?.state
            if (current == State.QUEUED || current == State.SENDING) return
            update(key, Status(State.QUEUED))
            jobs[key] = scope.launch {
                try {
                    sendMutex.withLock {
                        update(key, Status(State.SENDING, progress = null))
                        val result = upload { p -> updateProgress(key, p) }
                        if (result.isSuccess) {
                            update(key, Status(State.SENT))
                        } else {
                            val message = result.exceptionOrNull()?.message
                            update(key, Status(State.FAILED, error = message))
                        }
                    }
                } catch (e: CancellationException) {
                    // 止められた写真は何も無かった状態に戻す
                    remove(key)
                    throw e
                } catch (t: Throwable) {
                    update(key, Status(State.FAILED, error = t.message))
                } finally {
                    synchronized(lock) { jobs.remove(key) }
                }
            }
        }
    }

    /** [key] の写真の送信を止める（順番待ちなら順番から外す）。送り終えた・失敗した写真には何もしない */
    fun cancel(key: String) {
        val job = synchronized(lock) {
            val state = _statuses.value[key]?.state
            if (state == State.QUEUED || state == State.SENDING) jobs[key] else null
        }
        job?.cancel()
    }

    /** 失敗・送信済みの表示を消す */
    fun dismiss(key: String) {
        val state = _statuses.value[key]?.state
        if (state == State.FAILED || state == State.SENT) remove(key)
    }

    /** 失敗した写真の数 */
    fun failedCount(): Int = _statuses.value.values.count { it.state == State.FAILED }

    /** 進み具合は 1% 単位で変わったときだけ知らせる（数 KB 読むたびに画面を描き直さない） */
    private fun updateProgress(key: String, progress: Float?) {
        val current = _statuses.value[key]
        if (current?.state == State.SENDING && percentOf(current.progress) == percentOf(progress)) return
        update(key, Status(State.SENDING, progress = progress))
    }

    private fun percentOf(progress: Float?): Int? = progress?.let { (it * 100).toInt() }

    private fun update(key: String, status: Status) {
        synchronized(lock) { _statuses.value = _statuses.value + (key to status) }
    }

    private fun remove(key: String) {
        synchronized(lock) { _statuses.value = _statuses.value - key }
    }
}

/** 進み具合（送った量・全体の量）を 0〜1 にする。全体が分からないときは null */
fun uploadProgressFraction(sent: Long, total: Long): Float? =
    if (total <= 0L) null else (sent.toFloat() / total.toFloat()).coerceIn(0f, 1f)

/**
 * 送信に失敗したときの、画面の下に出すお知らせの文。
 * PC に届かなかった（アドレス不明・接続できない）ときは「PC が見つかりません」にまとめ、それ以外は理由をそのまま添える。
 */
fun sendFailureNotice(message: String?): String {
    val m = message.orEmpty()
    val notFound = m.isBlank() ||
        m.contains("アドレスが不明") ||
        m.contains("接続されていません") ||
        m.contains("Failed to connect", ignoreCase = true) ||
        m.contains("timeout", ignoreCase = true) ||
        m.contains("Unable to resolve", ignoreCase = true) ||
        m.contains("Connection refused", ignoreCase = true) ||
        m.contains("No route", ignoreCase = true) ||
        m.contains("Network is unreachable", ignoreCase = true)
    return if (notFound) "PC が見つかりません" else "送信できませんでした：$m"
}
