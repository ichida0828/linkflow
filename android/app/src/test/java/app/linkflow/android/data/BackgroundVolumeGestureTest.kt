package app.linkflow.android.data

import app.linkflow.android.data.BackgroundVolumeGesture.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackgroundVolumeGestureTest {

    private val up = 1
    private val down = -1

    @Test
    fun volumeDown_togglesPointerEachPress() {
        val g = BackgroundVolumeGesture()
        assertEquals(listOf(Action.TOGGLE_POINTER), g.onAdjust(down, 1000))
        assertEquals(listOf(Action.TOGGLE_POINTER), g.onAdjust(down, 1500))
        assertEquals(listOf(Action.TOGGLE_POINTER), g.onAdjust(down, 3000))
    }

    @Test
    fun volumeDown_repeatUnder100ms_isIgnored_andChainContinues() {
        val g = BackgroundVolumeGesture()
        assertEquals(listOf(Action.TOGGLE_POINTER), g.onAdjust(down, 1000))
        // 押しっぱなしの繰り返し（50ms ごと）は無視。無視した呼び出しも基準時刻になる
        assertEquals(emptyList<Action>(), g.onAdjust(down, 1050))
        assertEquals(emptyList<Action>(), g.onAdjust(down, 1100))
        assertEquals(emptyList<Action>(), g.onAdjust(down, 1150))
        // 100ms ちょうど空いたら新しい押下
        assertEquals(listOf(Action.TOGGLE_POINTER), g.onAdjust(down, 1250))
    }

    @Test
    fun volumeUp_single_isNextAfterWait() {
        val g = BackgroundVolumeGesture()
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1000))
        assertEquals(1351L, g.pendingFlushAtMs())
        assertEquals(emptyList<Action>(), g.tick(1200))
        assertEquals(emptyList<Action>(), g.tick(1350))
        assertEquals(listOf(Action.NEXT), g.tick(1351))
        assertNull(g.pendingFlushAtMs())
        // 二重に確定しない
        assertEquals(emptyList<Action>(), g.tick(2000))
    }

    @Test
    fun volumeUp_twiceWithin350ms_isPrevOnly() {
        val g = BackgroundVolumeGesture()
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1000))
        assertEquals(listOf(Action.PREV), g.onAdjust(up, 1200))
        assertNull(g.pendingFlushAtMs())
        // 次へは送られない
        assertEquals(emptyList<Action>(), g.tick(5000))
    }

    @Test
    fun volumeUp_secondAtExactly350ms_isStillPrev() {
        val g = BackgroundVolumeGesture()
        g.onAdjust(up, 1000)
        assertEquals(listOf(Action.PREV), g.onAdjust(up, 1350))
    }

    @Test
    fun volumeUp_secondAfterWindow_flushesNextThenStartsNewPending() {
        val g = BackgroundVolumeGesture()
        g.onAdjust(up, 1000)
        // tick が間に合わないまま 2 回目が来ても、先に「次へ」を返し、2 回目は新しい 1 回目になる
        assertEquals(listOf(Action.NEXT), g.onAdjust(up, 1400))
        assertEquals(1751L, g.pendingFlushAtMs())
        assertEquals(listOf(Action.NEXT), g.tick(1751))
    }

    @Test
    fun volumeUp_repeatUnder100ms_isNotTreatedAsSecondPress() {
        val g = BackgroundVolumeGesture()
        g.onAdjust(up, 1000)
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1050))
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1100))
        // 繰り返しでは前へにならず、保留は最初の押下から数える
        assertEquals(listOf(Action.NEXT), g.tick(1351))
    }

    @Test
    fun volumeUp_afterPrev_nextPressStartsFresh() {
        val g = BackgroundVolumeGesture()
        g.onAdjust(up, 1000)
        g.onAdjust(up, 1200)
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1400))
        assertEquals(listOf(Action.NEXT), g.tick(1751))
    }

    @Test
    fun volumeUp_holdFor600ms_sendsNextThenAnotherNext() {
        // 押しっぱなし: 初回、約 500ms 後に最初の繰り返し（100ms 以上空くので新しい押下扱い）、以後 50ms ごと
        val g = BackgroundVolumeGesture()
        g.onAdjust(up, 1000)
        assertEquals(listOf(Action.NEXT), g.onAdjust(up, 1500))
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1550))
        assertEquals(emptyList<Action>(), g.onAdjust(up, 1600))
        assertEquals(listOf(Action.NEXT), g.tick(1851))
    }

    @Test
    fun upAndDown_areIndependent() {
        val g = BackgroundVolumeGesture()
        g.onAdjust(up, 1000)
        assertEquals(listOf(Action.TOGGLE_POINTER), g.onAdjust(down, 1020))
        assertEquals(listOf(Action.PREV), g.onAdjust(up, 1200))
    }

    @Test
    fun zeroDirection_isIgnored_andResetClearsPending() {
        val g = BackgroundVolumeGesture()
        assertEquals(emptyList<Action>(), g.onAdjust(0, 1000))
        g.onAdjust(up, 1000)
        g.reset()
        assertNull(g.pendingFlushAtMs())
        assertEquals(emptyList<Action>(), g.tick(9999))
    }
}
