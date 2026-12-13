package app.linkflow.android.data

/**
 * 画面表示中の本体ボタンの判定（Android に依存しない）。時刻はすべて引数で渡す。
 * 裏にいるときの音量ボタン操作（[BackgroundVolumeGesture]）と同じ感覚にそろえる。
 */

/**
 * ポインターに割り当てたボタンの「短押し／長押し」の判定。
 *
 * - 押してから離すまで [longPressMs] 未満（短押し）: 表示が切り替わる。出ていなければ出して出しっぱなし、出ていれば消す。
 * - [longPressMs] 以上（長押し）: 押している間だけ表示し、離すと消える。
 * - 出しっぱなしの状態で押したら、その押下で消す（離したときに再び出さない）。
 *
 * シャッターの半押し（FOCUS）→全押し（CAMERA）のように複数のキーが同時に押されることがあるので、
 * 押下中のキーは [PointerKeyState] の集合（OR）で持つ。最初のキーを押してから最後のキーが離れるまでを 1 回の押下とみなす。
 * 押しっぱなしの繰り返し信号は呼び出し側で無視する（DOWN の repeatCount > 0 は渡さない）。
 */
class PointerPressGesture(private val longPressMs: Long = DEFAULT_LONG_PRESS_MS) {

    companion object {
        const val DEFAULT_LONG_PRESS_MS = 400L
    }

    /** 1 回のキー操作の結果。[active] はキー側がポインターを出したい状態、[toggledOff] は出しっぱなしを押下で消したとき */
    data class Result(val active: Boolean, val toggledOff: Boolean)

    private val held = PointerKeyState()
    private var pressStartMs = 0L

    /** 出しっぱなし（短押しで出した状態） */
    private var latched = false

    /** 出しっぱなしを押下で消した押下の途中（離したときに再び出さない） */
    private var swallowed = false

    /** キー側がポインターを出したいか（押している間、または出しっぱなし） */
    @get:Synchronized
    val isActive: Boolean get() = (held.isActive && !swallowed) || latched

    @Synchronized
    fun onKey(keyCode: Int, down: Boolean, nowMs: Long): Result {
        var toggledOff = false
        if (down) {
            if (!held.isActive) {
                // 1 回の押下の始まり
                pressStartMs = nowMs
                if (latched) {
                    latched = false
                    swallowed = true
                    toggledOff = true
                }
            }
            held.onKey(keyCode, down = true)
        } else {
            val wasHeld = held.isActive
            held.onKey(keyCode, down = false)
            if (wasHeld && !held.isActive) {
                // 最後のキーが離れた
                if (swallowed) {
                    swallowed = false
                } else if (nowMs - pressStartMs < longPressMs) {
                    latched = true
                }
            }
        }
        return Result(isActive, toggledOff)
    }

    /** 画面を離れたときなど。出しっぱなしも含めてすべて解除する */
    @Synchronized
    fun clear() {
        held.clear()
        latched = false
        swallowed = false
    }
}

/**
 * 「前へ」にボタンを割り当てていないときの、「次へ」のすばやい 2 回押し。
 *
 * 「次へ」の 1 回目は 2 回押しかどうかを見分けるため [doublePressMs] だけ保留し、
 * そのあいだに 2 回目が来れば「前へ」だけを返し（「次へ」は送らない）、来なければ「次へ」にする。
 * 境界: 1 回目から 2 回目までが [doublePressMs] 以下なら 2 回押し、超えたら別々の 1 回ずつ。
 * 保留の確定は [tick] で行う（呼び出し側が [pendingFlushAtMs] の時刻に呼ぶ）。
 */
class DoublePressGesture(private val doublePressMs: Long = DEFAULT_DOUBLE_PRESS_MS) {

    enum class Action { NEXT, PREV }

    companion object {
        const val DEFAULT_DOUBLE_PRESS_MS = BackgroundVolumeGesture.DEFAULT_DOUBLE_PRESS_MS
    }

    /** 1 回目の時刻（2 回目を待っている間だけ入る） */
    private var pendingMs: Long? = null

    /** 「次へ」が押された。保留していた分が期限切れなら、先にその「次へ」を返す */
    @Synchronized
    fun onPress(nowMs: Long): List<Action> {
        val result = ArrayList<Action>(2)
        result += flushExpired(nowMs)
        if (pendingMs != null) {
            pendingMs = null
            result += Action.PREV
        } else {
            pendingMs = nowMs
        }
        return result
    }

    /** 時刻 nowMs になった。保留の期限が過ぎていれば「次へ」を確定して返す */
    @Synchronized
    fun tick(nowMs: Long): List<Action> = flushExpired(nowMs)

    /** 保留中の「次へ」を確定してよい時刻（保留が無ければ null）。この時刻に tick を呼ぶ */
    @Synchronized
    fun pendingFlushAtMs(): Long? = pendingMs?.let { it + doublePressMs + 1 }

    /** 期限を待たず、保留中の「次へ」をいま確定する（割り当てを変えたときなど） */
    @Synchronized
    fun flushNow(): List<Action> {
        if (pendingMs == null) return emptyList()
        pendingMs = null
        return listOf(Action.NEXT)
    }

    @Synchronized
    fun reset() {
        pendingMs = null
    }

    private fun flushExpired(nowMs: Long): List<Action> {
        val pending = pendingMs ?: return emptyList()
        if (nowMs - pending <= doublePressMs) return emptyList()
        pendingMs = null
        return listOf(Action.NEXT)
    }
}
