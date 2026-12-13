package app.linkflow.android.data

/**
 * 裏で音量ボタンを受け取るときの判定（Android に依存しない）。
 * 裏では音量の変化（上がった／下がった）しか分からず「離した」が分からないため、押すたびの向きと時刻から操作を決める。
 *
 * - 音量−：押すたびに「ポインター表示／非表示の切り替え」
 * - 音量＋：1 回で「次へ」、すばやく 2 回で「前へ」。
 *   1 回目は 2 回押しかどうかを見分けるため [doublePressMs] だけ保留し、そのあいだに 2 回目が来なければ「次へ」にする。
 * - 押しっぱなしで届く繰り返し（前回の同じ向きの呼び出しから [repeatGapMs] 未満）は無視する。
 *
 * 時刻はすべて引数で渡す（テストしやすくするため）。
 */
class BackgroundVolumeGesture(
    private val repeatGapMs: Long = DEFAULT_REPEAT_GAP_MS,
    private val doublePressMs: Long = DEFAULT_DOUBLE_PRESS_MS,
) {
    enum class Action { TOGGLE_POINTER, NEXT, PREV }

    companion object {
        const val DEFAULT_REPEAT_GAP_MS = 100L
        const val DEFAULT_DOUBLE_PRESS_MS = 350L
    }

    private var lastDownMs: Long? = null
    private var lastUpMs: Long? = null

    /** 音量＋の 1 回目の時刻（2 回目を待っている間だけ入る） */
    private var pendingUpMs: Long? = null

    /**
     * 音量ボタンが押された（direction: 上げる = +1、下げる = -1）。
     * 返す操作は呼び出し側で実行する。保留していた「次へ」が期限切れなら、先にそれを返す。
     */
    @Synchronized
    fun onAdjust(direction: Int, nowMs: Long): List<Action> {
        if (direction == 0) return emptyList()
        val result = ArrayList<Action>(2)
        result += flushExpired(nowMs)
        if (direction < 0) {
            val last = lastDownMs
            lastDownMs = nowMs
            if (last != null && nowMs - last < repeatGapMs) return result
            result += Action.TOGGLE_POINTER
            return result
        }
        val last = lastUpMs
        lastUpMs = nowMs
        if (last != null && nowMs - last < repeatGapMs) return result
        val pending = pendingUpMs
        if (pending != null) {
            // 保留中に 2 回目が来た: 「次へ」は送らず「前へ」だけ
            pendingUpMs = null
            result += Action.PREV
        } else {
            pendingUpMs = nowMs
        }
        return result
    }

    /** 時刻 nowMs になった。保留の期限が過ぎていれば「次へ」を確定して返す */
    @Synchronized
    fun tick(nowMs: Long): List<Action> = flushExpired(nowMs)

    /** 保留中の「次へ」を確定してよい時刻（保留が無ければ null）。この時刻に tick を呼ぶ */
    @Synchronized
    fun pendingFlushAtMs(): Long? = pendingUpMs?.let { it + doublePressMs + 1 }

    @Synchronized
    fun reset() {
        lastDownMs = null
        lastUpMs = null
        pendingUpMs = null
    }

    private fun flushExpired(nowMs: Long): List<Action> {
        val pending = pendingUpMs ?: return emptyList()
        if (nowMs - pending <= doublePressMs) return emptyList()
        pendingUpMs = null
        return listOf(Action.NEXT)
    }
}
