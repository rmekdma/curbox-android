package neth.iecal.curbox.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class DndRequestTest {
    private val applied = mutableListOf<Boolean>()
    private val request: DndRequest = DndRequest { applied += isOn() }

    private fun isOn() = request.isOn

    @Test
    fun endingATurnedOnRequestTurnsItOff() {
        request.set(true)
        request.end()

        assertEquals(listOf(true, false), applied)
    }

    /** Another app may have turned Do Not Disturb on, so a feature that never asked stays silent. */
    @Test
    fun endingARequestThatWasNeverOnChangesNothing() {
        request.end()

        assertEquals(emptyList<Boolean>(), applied)
    }

    @Test
    fun workStillFinishingAfterTheEndCannotTurnItOnAgain() {
        request.set(true)
        request.end()
        request.set(true)

        assertEquals(listOf(true, false), applied)
    }
}
