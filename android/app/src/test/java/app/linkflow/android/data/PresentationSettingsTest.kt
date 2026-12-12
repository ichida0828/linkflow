package app.linkflow.android.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PresentationSettingsTest {

    private lateinit var prefs: android.content.SharedPreferences

    @Before
    fun setUp() {
        prefs = RuntimeEnvironment.getApplication()
            .getSharedPreferences("test_presentation_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test
    fun defaults_whenNothingSaved() {
        val s = PresentationSettings(prefs, hasCameraKey = true)
        assertEquals(PresentationKeys.defaultBindings(true), s.bindings)
        assertEquals("external", s.displayTarget)
        assertEquals(30f, s.sensitivityDeg, 0f)
    }

    @Test
    fun savedValues_persistAndNoneIsDistinctFromDefault() {
        val s = PresentationSettings(prefs, hasCameraKey = false)
        s.bindings = KeyBindings(pointer = PresentationKeys.KEYCODE_FOCUS, next = PresentationKeys.NONE, prev = 93)
        s.displayTarget = "primary"
        s.sensitivityDeg = 45f
        val again = PresentationSettings(prefs, hasCameraKey = false)
        assertEquals(PresentationKeys.KEYCODE_FOCUS, again.bindings.pointer)
        assertEquals(PresentationKeys.NONE, again.bindings.next) // 既定の音量＋に戻らない
        assertEquals(93, again.bindings.prev)
        assertEquals("primary", again.displayTarget)
        assertEquals(45f, again.sensitivityDeg, 0f)
    }

    @Test
    fun sensitivity_isClampedToRange() {
        val s = PresentationSettings(prefs, hasCameraKey = false)
        s.sensitivityDeg = 5f
        assertEquals(15f, s.sensitivityDeg, 0f)
        s.sensitivityDeg = 500f
        assertEquals(60f, s.sensitivityDeg, 0f)
    }
}
