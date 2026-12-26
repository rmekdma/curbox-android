package neth.iecal.curbox.services

import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HasLeftAppTest {
    @Test
    fun anAppOnScreenIsStillThereWhileTheOtherHalfIsInUse() {
        assertFalse(hasLeft(onScreen = windows(VIDEO, CALCULATOR), front = CALCULATOR))
    }

    @Test
    fun anAppWhoseWindowIsGoneWasLeft() {
        assertTrue(hasLeft(onScreen = windows(CALCULATOR), front = CALCULATOR))
        // The window list is newer evidence than the active window.
        assertTrue(hasLeft(onScreen = windows(CALCULATOR), front = VIDEO))
    }

    @Test
    fun anUnreadableWindowMayBeTheApp() {
        assertFalse(hasLeft(onScreen = ApplicationWindowsFact(setOf(CALCULATOR), unknownSlotCount = 1), front = CALCULATOR))
    }

    @Test
    fun withoutAnyAppWindowTheActiveWindowDecides() {
        assertTrue(hasLeft(onScreen = windows(), front = "com.android.systemui"))
        assertFalse(hasLeft(onScreen = windows(), front = VIDEO))
        assertFalse(hasLeft(onScreen = windows(), front = null))
    }

    @Test
    fun aScreenThatIsOffShowsNoApp() {
        assertTrue(hasLeft(onScreen = windows(VIDEO), front = VIDEO, screenOn = false))
    }

    private fun hasLeft(onScreen: ApplicationWindowsFact, front: String?, screenOn: Boolean = true) =
        hasLeftApp(VIDEO, screenOn, { onScreen }, { front })

    private fun windows(vararg packages: String) = ApplicationWindowsFact(packages.toSet())

    private companion object {
        const val VIDEO = "test.video"
        const val CALCULATOR = "test.calculator"
    }
}
