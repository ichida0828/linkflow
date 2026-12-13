package app.linkflow.android.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PresentationBackgroundSessionTest {
    @Test
    fun baseline_isMiddleOfRange() {
        assertEquals(7, PresentationBackgroundSession.baselineFor(15))
        assertEquals(12, PresentationBackgroundSession.baselineFor(25))
        assertEquals(1, PresentationBackgroundSession.baselineFor(2))
    }

    @Test
    fun baseline_tooSmallRange_isUnusable() {
        assertEquals(-1, PresentationBackgroundSession.baselineFor(1))
        assertEquals(-1, PresentationBackgroundSession.baselineFor(0))
    }

    @Test
    fun direction_fromBaseline() {
        assertEquals(1, PresentationBackgroundSession.directionOf(7, 8))
        assertEquals(-1, PresentationBackgroundSession.directionOf(7, 6))
        assertEquals(1, PresentationBackgroundSession.directionOf(7, 9))
        assertEquals(0, PresentationBackgroundSession.directionOf(7, 7))
    }
}
