package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.domain.apprules.GuardianScreenConfirmation.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianScreenConfirmationTest {
    private val receipt = GuardianApprovalWorkReceipt.RuleSkip(
        ruleId = "usage",
        useDayId = "2026-12-25",
        skipFromMs = 10L,
        skipUntilMs = 20L,
        useDayGenerationStartedAtMs = 0L
    )

    private fun checking(checkId: String = "check-1") =
        GuardianScreenConfirmation.started(null, "skip-1", receipt, checkId)

    @Test
    fun anAnswerAfterTheScreenGaveUpStillApplies() {
        assertEquals(Phase.ANSWERED, checking().failed().answered().phase)
    }

    @Test
    fun aFailureAfterAnAnswerOffersToCheckAgain() {
        val failed = checking().answered().failed()

        assertEquals(Phase.FAILED, failed.phase)
        assertTrue(failed.isUnanswered)
    }

    @Test
    fun aNewApprovalKeepsTheConnectionThatThePreviousOneAsked() {
        val previous = checking().askedOn("connection-1").answered()

        val next = GuardianScreenConfirmation.started(previous, "skip-2", receipt, "check-2")

        assertEquals("connection-1", next.askedConnectionId)
        assertEquals("skip-2", next.operationId)
        assertTrue(next.isChecking("check-2"))
        assertNull(checking().askedConnectionId)
    }

    @Test
    fun checkingAgainKeepsTheApprovalAndTheAskedConnection() {
        val again = checking().askedOn("connection-1").failed().checkingAgain("check-2")

        assertEquals("skip-1", again.operationId)
        assertEquals(receipt, again.receipt)
        assertEquals("connection-1", again.askedConnectionId)
        assertTrue(again.isChecking("check-2"))
    }

    @Test
    fun aLateTimerOfAnEarlierCheckDoesNotMatchTheCurrentOne() {
        val again = checking("check-1").failed().checkingAgain("check-2")

        assertFalse(again.isChecking("check-1"))
        assertTrue(again.isChecking("check-2"))
    }

    @Test
    fun aCheckThatEndedIsNoLongerBeingWaitedFor() {
        assertFalse(checking().failed().isChecking("check-1"))
        assertFalse(checking().answered().isChecking("check-1"))
        assertFalse(checking().answered().isUnanswered)
    }
}
