package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayPlacementTest {
    @Test
    fun yForKeepsTheViewOnScreen() {
        assertEquals(0, OverlayPlacement.yFor(0f, 2000, 400))
        assertEquals(1600, OverlayPlacement.yFor(1f, 2000, 400))
        assertEquals(800, OverlayPlacement.yFor(0.5f, 2000, 400))
        // 範囲外の割合は画面内に収める
        assertEquals(1600, OverlayPlacement.yFor(3f, 2000, 400))
        assertEquals(0, OverlayPlacement.yFor(-1f, 2000, 400))
    }

    @Test
    fun yForWhenViewIsTallerThanScreen() {
        assertEquals(0, OverlayPlacement.yFor(0.5f, 300, 400))
    }

    @Test
    fun fractionRoundTrips() {
        val y = OverlayPlacement.yFor(0.3f, 2400, 600)
        assertEquals(0.3f, OverlayPlacement.fractionFor(y, 2400, 600), 0.001f)
        assertEquals(1f, OverlayPlacement.fractionFor(5000, 2400, 600), 0f)
        assertEquals(OverlayPlacement.DEFAULT_Y_FRACTION, OverlayPlacement.fractionFor(10, 300, 400), 0f)
    }

    @Test
    fun nanFallsBackToDefault() {
        assertEquals(OverlayPlacement.DEFAULT_Y_FRACTION, OverlayPlacement.clampFraction(Float.NaN), 0f)
    }

    @Test
    fun snapsToTheNearerEdge() {
        assertTrue(OverlayPlacement.snapToLeft(100f, 1080))
        assertFalse(OverlayPlacement.snapToLeft(900f, 1080))
        assertFalse(OverlayPlacement.snapToLeft(540f, 1080))
    }
}
