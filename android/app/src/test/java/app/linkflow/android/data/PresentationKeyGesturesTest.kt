package app.linkflow.android.data

import app.linkflow.android.data.DoublePressGesture.Action
import app.linkflow.android.data.PresentationKeys.KEYCODE_CAMERA
import app.linkflow.android.data.PresentationKeys.KEYCODE_FOCUS
import app.linkflow.android.data.PresentationKeys.KEYCODE_VOLUME_DOWN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresentationKeyGesturesTest {

    private val key = KEYCODE_VOLUME_DOWN

    // ---- PointerPressGesture ----

    @Test
    fun pointer_shortPress_latchesOn_andStaysAfterRelease() {
        val g = PointerPressGesture()
        assertTrue(g.onKey(key, true, 1000).active)       // 押している間は出る
        assertTrue(g.onKey(key, false, 1399).active)      // 399ms: 短押し → 出しっぱなし
        assertTrue(g.isActive)
    }

    @Test
    fun pointer_longPress_showsWhileHeld_thenOff() {
        val g = PointerPressGesture()
        assertTrue(g.onKey(key, true, 1000).active)
        assertFalse(g.onKey(key, false, 1400).active)     // 400ms ちょうどは長押し
        assertFalse(g.isActive)
    }

    @Test
    fun pointer_pressWhileLatched_turnsOffImmediately_andReleaseDoesNotReshow() {
        val g = PointerPressGesture()
        g.onKey(key, true, 0); g.onKey(key, false, 100)   // 出しっぱなし
        val down = g.onKey(key, true, 5000)
        assertFalse(down.active)
        assertTrue(down.toggledOff)
        val up = g.onKey(key, false, 5100)                // 短く離しても再び出さない
        assertFalse(up.active)
        assertFalse(up.toggledOff)
        // 次の短押しはまた出る
        assertTrue(g.onKey(key, true, 6000).active)
        assertTrue(g.onKey(key, false, 6100).active)
    }

    @Test
    fun pointer_pressWhileLatched_longHold_doesNotReshow() {
        val g = PointerPressGesture()
        g.onKey(key, true, 0); g.onKey(key, false, 100)
        assertFalse(g.onKey(key, true, 5000).active)
        assertFalse(g.onKey(key, false, 6000).active)
        assertFalse(g.isActive)
    }

    @Test
    fun pointer_shutterHalfThenFull_isOneSinglePress() {
        val g = PointerPressGesture()
        assertTrue(g.onKey(KEYCODE_FOCUS, true, 0).active)
        assertTrue(g.onKey(KEYCODE_CAMERA, true, 150).active)
        assertTrue(g.onKey(KEYCODE_FOCUS, false, 200).active)   // 片方が離れても継続
        // 最初に押してから最後に離すまで 300ms: 短押し → 出しっぱなし
        assertTrue(g.onKey(KEYCODE_CAMERA, false, 300).active)
        assertTrue(g.isActive)
    }

    @Test
    fun pointer_shutterHalfThenFull_longHold_turnsOffOnRelease() {
        val g = PointerPressGesture()
        g.onKey(KEYCODE_FOCUS, true, 0)
        g.onKey(KEYCODE_CAMERA, true, 300)
        g.onKey(KEYCODE_FOCUS, false, 500)
        assertTrue(g.isActive)
        assertFalse(g.onKey(KEYCODE_CAMERA, false, 700).active)
    }

    @Test
    fun pointer_duplicateDownAndStrayUp_areHarmless() {
        val g = PointerPressGesture()
        assertFalse(g.onKey(key, false, 0).active)        // 対応する DOWN の無い UP
        assertFalse(g.isActive)
        g.onKey(key, true, 1000)
        g.onKey(key, true, 1100)                          // 同じキーの重複 DOWN（時刻は最初のまま）
        assertFalse(g.onKey(key, false, 1500).active)     // 500ms: 長押し
    }

    @Test
    fun pointer_clear_releasesLatchedAndHeld() {
        val g = PointerPressGesture()
        g.onKey(key, true, 0); g.onKey(key, false, 50)
        assertTrue(g.isActive)
        g.clear()
        assertFalse(g.isActive)
        g.onKey(key, true, 100)
        g.clear()
        assertFalse(g.isActive)
        // clear 後の取りこぼした UP で出しっぱなしにならない
        assertFalse(g.onKey(key, false, 120).active)
    }

    // ---- DoublePressGesture ----

    @Test
    fun double_singlePress_isNextAfterWindow() {
        val g = DoublePressGesture()
        assertEquals(emptyList<Action>(), g.onPress(1000))
        assertEquals(1351L, g.pendingFlushAtMs())
        assertEquals(emptyList<Action>(), g.tick(1350))   // 350ms ちょうどはまだ待つ
        assertEquals(listOf(Action.NEXT), g.tick(1351))
        assertNull(g.pendingFlushAtMs())
        assertEquals(emptyList<Action>(), g.tick(5000))
    }

    @Test
    fun double_twoPressesWithin350ms_isPrevOnly() {
        val g = DoublePressGesture()
        g.onPress(1000)
        assertEquals(listOf(Action.PREV), g.onPress(1350))  // 350ms ちょうどは 2 回押し
        assertNull(g.pendingFlushAtMs())
        assertEquals(emptyList<Action>(), g.tick(3000))      // 次へは送られない
    }

    @Test
    fun double_secondPressAfter351ms_flushesNextAndStartsNewPending() {
        val g = DoublePressGesture()
        g.onPress(1000)
        assertEquals(listOf(Action.NEXT), g.onPress(1351))
        assertEquals(1702L, g.pendingFlushAtMs())
        assertEquals(listOf(Action.NEXT), g.tick(1702))
    }

    @Test
    fun double_thirdPressStartsNewPair() {
        val g = DoublePressGesture()
        g.onPress(0)
        assertEquals(listOf(Action.PREV), g.onPress(100))
        assertEquals(emptyList<Action>(), g.onPress(200))   // 3 回目は新しい 1 回目
        assertEquals(listOf(Action.PREV), g.onPress(300))
    }

    @Test
    fun double_flushNowAndReset() {
        val g = DoublePressGesture()
        assertEquals(emptyList<Action>(), g.flushNow())
        g.onPress(0)
        assertEquals(listOf(Action.NEXT), g.flushNow())
        assertNull(g.pendingFlushAtMs())
        g.onPress(10)
        g.reset()
        assertNull(g.pendingFlushAtMs())
        assertEquals(emptyList<Action>(), g.tick(10_000))
    }
}
