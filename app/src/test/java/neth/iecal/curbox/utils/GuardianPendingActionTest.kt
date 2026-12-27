package neth.iecal.curbox.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class GuardianPendingActionTest {
    private val pending = GuardianPendingAction()
    private val ran = mutableListOf<String>()

    @Test
    fun aHeldActionRunsExactlyOnceAfterTheContentIsRevealed() {
        pending.submit(sessionValid = false) { ran += "export" }
        assertEquals(emptyList<String>(), ran)

        pending.onContentRevealed()
        pending.onContentRevealed()
        assertEquals(listOf("export"), ran)
    }

    @Test
    fun aNewerHeldActionReplacesTheOlderOne() {
        pending.submit(sessionValid = false) { ran += "old" }
        pending.submit(sessionValid = false) { ran += "new" }

        pending.onContentRevealed()
        assertEquals(listOf("new"), ran)
    }

    @Test
    fun anActionInAValidSessionRunsAtOnce() {
        pending.submit(sessionValid = true) { ran += "export" }
        assertEquals(listOf("export"), ran)

        pending.onContentRevealed()
        assertEquals(listOf("export"), ran)
    }
}
