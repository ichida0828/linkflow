package app.linkflow.android.data

import app.linkflow.android.data.PresentationKeys.KEYCODE_CAMERA
import app.linkflow.android.data.PresentationKeys.KEYCODE_FOCUS
import app.linkflow.android.data.PresentationKeys.KEYCODE_VOLUME_DOWN
import app.linkflow.android.data.PresentationKeys.KEYCODE_VOLUME_UP
import app.linkflow.android.data.PresentationKeys.NONE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresentationKeysTest {

    @Test
    fun defaults_volumeKeysAndOptionalShutter() {
        val noCamera = PresentationKeys.defaultBindings(hasCameraKey = false)
        assertEquals(NONE, noCamera.pointer)
        assertEquals(KEYCODE_VOLUME_UP, noCamera.next)
        assertEquals(KEYCODE_VOLUME_DOWN, noCamera.prev)
        val withCamera = PresentationKeys.defaultBindings(hasCameraKey = true)
        assertEquals(KEYCODE_CAMERA, withCamera.pointer)
    }

    @Test
    fun actionFor_mapsAssignedKeys() {
        val b = PresentationKeys.defaultBindings(false)
        assertEquals(PresentationAction.NEXT, PresentationKeys.actionFor(b, KEYCODE_VOLUME_UP))
        assertEquals(PresentationAction.PREV, PresentationKeys.actionFor(b, KEYCODE_VOLUME_DOWN))
        assertNull(PresentationKeys.actionFor(b, 66))
        assertNull(PresentationKeys.actionFor(b, NONE))
        assertNull(PresentationKeys.actionFor(b, 0))
    }

    @Test
    fun actionFor_shutterBindingTreatsFocusAndCameraAsPointer() {
        val bCamera = KeyBindings(pointer = KEYCODE_CAMERA, next = KEYCODE_VOLUME_UP, prev = KEYCODE_VOLUME_DOWN)
        assertEquals(PresentationAction.POINTER, PresentationKeys.actionFor(bCamera, KEYCODE_CAMERA))
        assertEquals(PresentationAction.POINTER, PresentationKeys.actionFor(bCamera, KEYCODE_FOCUS))
        val bFocus = bCamera.copy(pointer = KEYCODE_FOCUS)
        assertEquals(PresentationAction.POINTER, PresentationKeys.actionFor(bFocus, KEYCODE_CAMERA))
        assertEquals(PresentationAction.POINTER, PresentationKeys.actionFor(bFocus, KEYCODE_FOCUS))
    }

    @Test
    fun actionFor_shutterNotOnPointerStaysOrdinary() {
        // ポインターが音量＋のとき、シャッターは対応なし（カメラ起動などはそのまま）
        val b = KeyBindings(pointer = KEYCODE_VOLUME_UP, next = NONE, prev = NONE)
        assertNull(PresentationKeys.actionFor(b, KEYCODE_CAMERA))
        assertEquals(PresentationAction.POINTER, PresentationKeys.actionFor(b, KEYCODE_VOLUME_UP))
    }

    @Test
    fun assign_movesKeyFromOtherAction() {
        val b = PresentationKeys.defaultBindings(false)
        val r = PresentationKeys.assign(b, PresentationAction.POINTER, KEYCODE_VOLUME_UP)
        assertEquals(KEYCODE_VOLUME_UP, r.pointer)
        assertEquals(NONE, r.next)
        assertEquals(KEYCODE_VOLUME_DOWN, r.prev)
    }

    @Test
    fun assign_shutterAsPointerClearsOtherShutterAssignments() {
        val b = KeyBindings(pointer = NONE, next = KEYCODE_FOCUS, prev = KEYCODE_VOLUME_DOWN)
        val r = PresentationKeys.assign(b, PresentationAction.POINTER, KEYCODE_CAMERA)
        assertEquals(KEYCODE_CAMERA, r.pointer)
        assertEquals(NONE, r.next)
        assertEquals(KEYCODE_VOLUME_DOWN, r.prev)
    }

    @Test
    fun assign_none_justClears() {
        val b = PresentationKeys.defaultBindings(true)
        val r = PresentationKeys.assign(b, PresentationAction.NEXT, NONE)
        assertEquals(NONE, r.next)
        assertEquals(KEYCODE_CAMERA, r.pointer)
    }

    @Test
    fun pointerKeyState_isOrOfHeldKeys() {
        val s = PointerKeyState()
        assertFalse(s.isActive)
        assertTrue(s.onKey(KEYCODE_FOCUS, down = true))   // 半押し
        assertTrue(s.onKey(KEYCODE_CAMERA, down = true))  // 全押し
        assertTrue(s.onKey(KEYCODE_FOCUS, down = false))  // 片方が離れても継続
        assertFalse(s.onKey(KEYCODE_CAMERA, down = false)) // 両方離れたら停止
        // 取りこぼした UP があっても clear で確実に止まる
        s.onKey(KEYCODE_FOCUS, down = true)
        s.clear()
        assertFalse(s.isActive)
    }

    @Test
    fun keyLabel_japaneseNamesAndFallback() {
        val fallback: (Int) -> String = { "KEYCODE_PAGE_DOWN" }
        assertEquals("音量＋", PresentationKeys.keyLabel(KEYCODE_VOLUME_UP, fallback))
        assertEquals("音量−", PresentationKeys.keyLabel(KEYCODE_VOLUME_DOWN, fallback))
        assertEquals("シャッター（全押し）", PresentationKeys.keyLabel(KEYCODE_CAMERA, fallback))
        assertEquals("シャッター（半押し）", PresentationKeys.keyLabel(KEYCODE_FOCUS, fallback))
        assertEquals("割り当てなし", PresentationKeys.keyLabel(NONE, fallback))
        assertEquals("Page down", PresentationKeys.keyLabel(93, fallback))
    }
}
