package app.linkflow.android.data

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 発表モードで別のアプリの上に重ねるボタンの位置の計算（純粋関数。テストする）。
 * 位置は「画面の高さのうち、どの割合の高さにあるか」で保存し、画面の大きさや向きが変わっても同じあたりに出す。
 */
object OverlayPlacement {
    /** 初めて出すときの高さ（右端の中ほど） */
    const val DEFAULT_Y_FRACTION = 0.45f

    fun clampFraction(fraction: Float): Float =
        if (fraction.isNaN()) DEFAULT_Y_FRACTION else fraction.coerceIn(0f, 1f)

    /** 保存した割合から、窓の上端の位置（px）を求める。画面からはみ出さない */
    fun yFor(fraction: Float, screenHeight: Int, viewHeight: Int): Int {
        val room = max(0, screenHeight - viewHeight)
        return (room * clampFraction(fraction)).roundToInt().coerceIn(0, room)
    }

    /** 窓の上端の位置（px）から、保存する割合を求める */
    fun fractionFor(y: Int, screenHeight: Int, viewHeight: Int): Float {
        val room = screenHeight - viewHeight
        if (room <= 0) return DEFAULT_Y_FRACTION
        return (y.toFloat() / room).coerceIn(0f, 1f)
    }

    /** 指を離した位置が画面の左半分なら左端に寄せる */
    fun snapToLeft(rawX: Float, screenWidth: Int): Boolean = rawX < screenWidth / 2f
}
