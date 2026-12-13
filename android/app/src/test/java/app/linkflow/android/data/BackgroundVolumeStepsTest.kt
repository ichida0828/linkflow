package app.linkflow.android.data

import app.linkflow.android.data.BackgroundVolumeGesture.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundVolumeStepsTest {
    private fun of(steps: Int) = BackgroundVolumeGesture.actionsForSteps(steps)

    @Test
    fun down_oddPresses_togglePointer() {
        assertEquals(listOf(Action.TOGGLE_POINTER), of(-1))
        assertEquals(listOf(Action.TOGGLE_POINTER), of(-3))
    }

    @Test
    fun down_evenPresses_cancelOut() {
        assertEquals(emptyList<Action>(), of(-2))
    }

    @Test
    fun up_onceIsNext_twiceOrMoreIsPrev() {
        assertEquals(listOf(Action.NEXT), of(1))
        assertEquals(listOf(Action.PREV), of(2))
        assertEquals(listOf(Action.PREV), of(5))
    }

    @Test
    fun noChange_doesNothing() {
        assertEquals(emptyList<Action>(), of(0))
    }
}
