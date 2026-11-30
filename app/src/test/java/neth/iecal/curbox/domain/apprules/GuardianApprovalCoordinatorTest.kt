package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt
import neth.iecal.curbox.data.models.GuardianApprovalGrantOrigin
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardianApprovalCoordinatorTest {
    private val receipt = GuardianApprovalGrantReceipt(
        ruleId = "usage",
        useDayId = "2026-10-07",
        grantedAtMs = 10L,
        grantedMillis = 15 * 60_000L
    )

    @Test
    fun timeoutFencesLateResultAndRetryReusesReceiptWithANewCheckIdentity() {
        val coordinator = GuardianApprovalCoordinator()
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(3L)))
        val workReceipt = GuardianApprovalWorkReceipt.Grant(
            receipt,
            GuardianApprovalGrantOrigin.DIRECT,
            0L
        )
        assertTrue(coordinator.beginConfirmation("screen-1", "grant-1", "check-1", workReceipt))
        assertFalse(coordinator.beginConfirmation("screen-1", "grant-1", "check-1", workReceipt))

        val expiredCheck = GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = "screen-1",
            operationId = "grant-1",
            checkId = "check-1",
            lifecycleGeneration = LifecycleGeneration(3L)
        )
        assertFalse(
            coordinator.timeOutConfirmation(
                expiredCheck.copy(lifecycleGeneration = LifecycleGeneration(2L))
            )
        )
        assertTrue(coordinator.timeOutConfirmation(expiredCheck))
        assertFalse(coordinator.completeConfirmation(expiredCheck))
        assertTrue(coordinator.retryConfirmation("screen-1", "grant-1", "check-2"))

        val current = coordinator.currentOwner()
        assertEquals("grant-1", current?.confirmation?.operationId)
        assertEquals("check-2", current?.confirmation?.checkId)
        assertEquals(
            workReceipt,
            current?.confirmation?.receipt
        )
        assertFalse(coordinator.completeConfirmation(expiredCheck))
        assertEquals(
            GuardianApprovalCoordinator.ConfirmationPhase.CHECKING,
            coordinator.currentOwner()?.confirmation?.phase
        )
        assertTrue(
            coordinator.completeConfirmation(
                expiredCheck.copy(checkId = "check-2")
            )
        )
    }

    @Test
    fun timedOutCheckCannotIssueAnAllowedOfferAndOfferedCheckCanStillTimeout() {
        val timedOut = newCheckingCoordinator("screen-offer-timeout", "check-timeout")
        val timedOutIdentity = checkIdentity("screen-offer-timeout", "check-timeout")

        assertTrue(timedOut.timeOutConfirmation(timedOutIdentity))
        assertFalse(timedOut.offerConfirmation(timedOutIdentity, "offer-late"))
        assertEquals(
            GuardianApprovalCoordinator.ConfirmationPhase.TIMED_OUT,
            timedOut.currentOwner()?.confirmation?.phase
        )

        val offered = newCheckingCoordinator("screen-offer", "check-offer")
        val offeredIdentity = checkIdentity("screen-offer", "check-offer")
        assertTrue(offered.offerConfirmation(offeredIdentity, "offer-current"))
        assertFalse(offered.offerConfirmation(offeredIdentity, "offer-duplicate"))

        assertTrue(offered.timeOutConfirmation(offeredIdentity))
        assertFalse(offered.completeConfirmation(offeredIdentity))
        assertEquals(
            GuardianApprovalCoordinator.ConfirmationPhase.TIMED_OUT,
            offered.currentOwner()?.confirmation?.phase
        )
    }

    private fun newCheckingCoordinator(screenRequestId: String, checkId: String) =
        GuardianApprovalCoordinator().apply {
            assertTrue(openScreen(screenRequestId, TARGET_PACKAGE, LifecycleGeneration(21L)))
            assertTrue(
                beginConfirmation(
                    screenRequestId,
                    operationId = "operation-$checkId",
                    checkId = checkId,
                    receipt = GuardianApprovalWorkReceipt.Grant(
                        receipt,
                        GuardianApprovalGrantOrigin.DIRECT,
                        21L
                    )
                )
            )
        }

    private fun checkIdentity(screenRequestId: String, checkId: String) =
        GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId,
            operationId = "operation-$checkId",
            checkId = checkId,
            lifecycleGeneration = LifecycleGeneration(21L)
        )

    @Test
    fun homeCancellationPreventsLateAllowFromCompletingTheScreenRequest() {
        val coordinator = GuardianApprovalCoordinator()
        assertTrue(coordinator.openScreen("screen-2", TARGET_PACKAGE, LifecycleGeneration(4L)))
        val workReceipt = GuardianApprovalWorkReceipt.Grant(
            receipt,
            GuardianApprovalGrantOrigin.DIRECT,
            4L
        )
        assertTrue(coordinator.beginConfirmation("screen-2", "grant-2", "check-1", workReceipt))

        assertTrue(coordinator.closeScreen("screen-2"))

        assertFalse(
            coordinator.completeConfirmation(
                GuardianApprovalCoordinator.CheckIdentity(
                    "screen-2",
                    "grant-2",
                    "check-1",
                    LifecycleGeneration(4L)
                )
            )
        )
        assertNull(coordinator.currentOwner())
    }

    @Test
    fun rebindRestartsOnlyTheCurrentReceiptAndFencesThePreviousGenerationCheck() {
        val coordinator = GuardianApprovalCoordinator()
        val originalGeneration = LifecycleGeneration(12L)
        val reconnectedGeneration = LifecycleGeneration(13L)
        val approval = GuardianApprovalWorkReceipt.Grant(
            grant = receipt,
            origin = GuardianApprovalGrantOrigin.DIRECT,
            useDayGenerationStartedAtMs = 7L
        )
        assertTrue(coordinator.openScreen("screen-live", TARGET_PACKAGE, originalGeneration))
        assertTrue(coordinator.beginConfirmation("screen-live", "grant-live", "check-old", approval))

        assertTrue(coordinator.closeScreen("screen-live"))
        assertTrue(coordinator.openScreen("screen-live", TARGET_PACKAGE, reconnectedGeneration))
        assertFalse(
            "a receipt from a previous screen must not be rebound under another request identity",
            coordinator.rebindConfirmation(
                screenRequestId = "screen-old",
                operationId = "grant-live",
                checkId = "check-current",
                receipt = approval,
                lifecycleGeneration = reconnectedGeneration
            )
        )
        assertFalse(
            "an older service generation must not bind a current screen",
            coordinator.rebindConfirmation(
                screenRequestId = "screen-live",
                operationId = "grant-live",
                checkId = "check-current",
                receipt = approval,
                lifecycleGeneration = originalGeneration
            )
        )
        assertTrue(
            coordinator.rebindConfirmation(
                screenRequestId = "screen-live",
                operationId = "grant-live",
                checkId = "check-current",
                receipt = approval,
                lifecycleGeneration = reconnectedGeneration
            )
        )
        assertFalse(
            "the previous check cannot complete after its request is rebound",
            coordinator.completeConfirmation(
                GuardianApprovalCoordinator.CheckIdentity(
                    "screen-live",
                    "grant-live",
                    "check-old",
                    originalGeneration
                )
            )
        )
        assertEquals(
            GuardianApprovalCoordinator.Confirmation(
                operationId = "grant-live",
                checkId = "check-current",
                receipt = approval,
                phase = GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
            ),
            coordinator.currentOwner()?.confirmation
        )
        assertTrue(
            coordinator.completeConfirmation(
                GuardianApprovalCoordinator.CheckIdentity(
                    "screen-live",
                    "grant-live",
                    "check-current",
                    reconnectedGeneration
                )
            )
        )
    }

    @Test
    fun lateConfirmationCannotReplaceOrCloseANewerApprovalOperation() {
        val coordinator = GuardianApprovalCoordinator()
        assertTrue(coordinator.openScreen("screen-3", TARGET_PACKAGE, LifecycleGeneration(5L)))
        val directReceipt = GuardianApprovalWorkReceipt.Grant(
            receipt,
            GuardianApprovalGrantOrigin.DIRECT,
            5L
        )
        assertTrue(coordinator.beginConfirmation("screen-3", "grant-3", "check-1", directReceipt))
        val oldCheck = GuardianApprovalCoordinator.CheckIdentity(
            "screen-3",
            "grant-3",
            "check-1",
            LifecycleGeneration(5L)
        )
        assertTrue(coordinator.completeConfirmation(oldCheck))

        val accumulatedReceipt = GuardianApprovalWorkReceipt.Grant(
            receipt.copy(grantedAtMs = 20L),
            GuardianApprovalGrantOrigin.ACCUMULATED_POOL,
            5L
        )
        assertTrue(
            coordinator.beginConfirmation(
                "screen-3",
                "grant-4",
                "check-2",
                accumulatedReceipt
            )
        )
        assertFalse(coordinator.completeConfirmation(oldCheck))

        val current = coordinator.currentOwner()
        assertEquals("screen-3", current?.screenRequestId)
        assertEquals("grant-4", current?.confirmation?.operationId)
    }

    @Test
    fun accumulatedConfirmationRetryKeepsItsEffectAndFencesDuplicateAndLateResults() {
        val coordinator = GuardianApprovalCoordinator()
        val receipt = GuardianApprovalWorkReceipt.Grant(
            grant = GuardianApprovalGrantReceipt(
                ruleId = "usage",
                useDayId = "2026-10-07",
                grantedAtMs = 100L,
                grantedMillis = 15 * 60_000L
            ),
            origin = GuardianApprovalGrantOrigin.ACCUMULATED_POOL,
            useDayGenerationStartedAtMs = 40L
        )
        assertTrue(coordinator.openScreen("screen-5", TARGET_PACKAGE, LifecycleGeneration(7L)))
        assertTrue(coordinator.beginConfirmation("screen-5", "acc-1", "check-1", receipt))
        assertFalse(coordinator.beginConfirmation("screen-5", "acc-1", "check-1", receipt))
        assertFalse(
            coordinator.beginConfirmation(
                "screen-5",
                "acc-1",
                "check-2",
                receipt.copy(
                    grant = receipt.grant.copy(grantedMillis = 30 * 60_000L)
                )
            )
        )

        val firstCheck = GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = "screen-5",
            operationId = "acc-1",
            checkId = "check-1",
            lifecycleGeneration = LifecycleGeneration(7L)
        )
        assertTrue(coordinator.timeOutConfirmation(firstCheck))
        assertFalse(coordinator.completeConfirmation(firstCheck))
        assertTrue(coordinator.retryConfirmation("screen-5", "acc-1", "check-2"))
        assertFalse(coordinator.completeConfirmation(firstCheck))
        val current = coordinator.currentOwner()?.confirmation
            ?: error("The accumulated confirmation should remain current.")
        assertEquals(receipt, current.receipt)
        assertEquals("check-2", current.checkId)
        val retry = firstCheck.copy(checkId = "check-2")
        assertTrue(coordinator.completeConfirmation(retry))
        assertFalse(coordinator.completeConfirmation(retry))
    }

    @Test
    fun skipConfirmationRetainsSkipIdentityInsteadOfBecomingGenericGranted() {
        val coordinator = GuardianApprovalCoordinator()
        val receipt = GuardianApprovalWorkReceipt.RuleSkip(
            ruleId = "night",
            useDayId = "2026-10-07",
            skipFromMs = 100L,
            skipUntilMs = 200L,
            useDayGenerationStartedAtMs = 40L
        )
        assertTrue(coordinator.openScreen("screen-6", TARGET_PACKAGE, LifecycleGeneration(8L)))
        assertTrue(coordinator.beginConfirmation("screen-6", "skip-1", "check-1", receipt))

        val current = coordinator.currentOwner()?.confirmation
            ?: error("The skip confirmation should remain current.")
        assertEquals(receipt, current.receipt)
        val check = GuardianApprovalCoordinator.CheckIdentity(
            screenRequestId = "screen-6",
            operationId = "skip-1",
            checkId = "check-1",
            lifecycleGeneration = LifecycleGeneration(8L)
        )
        assertTrue(coordinator.completeConfirmation(check))
        assertFalse(coordinator.completeConfirmation(check))
    }

    @Test
    fun launchThatIsNeverAcknowledgedStopsSuppressingANewLaunchAfterTheDeadline() {
        var nowMs = 1_000L
        val coordinator = GuardianApprovalCoordinator { nowMs }
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(1L)))
        nowMs += GuardianApprovalCoordinator.LAUNCH_ACK_TIMEOUT_MS - 1L
        assertTrue(coordinator.isActiveFor(TARGET_PACKAGE))

        nowMs += 1L
        assertFalse(coordinator.isActiveFor(TARGET_PACKAGE))
        assertNull(coordinator.currentOwner())

        assertTrue(coordinator.openScreen("screen-2", TARGET_PACKAGE, LifecycleGeneration(1L)))
        assertEquals("screen-2", coordinator.currentOwner()?.screenRequestId)
        assertTrue(coordinator.isActiveFor(TARGET_PACKAGE))
    }

    @Test
    fun acknowledgedLaunchKeepsSuppressingDuplicatesForAsLongAsTheScreenIsOpen() {
        var nowMs = 1_000L
        val coordinator = GuardianApprovalCoordinator { nowMs }
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(1L)))
        assertTrue(coordinator.markOpened("screen-1"))

        nowMs += 10 * GuardianApprovalCoordinator.LAUNCH_ACK_TIMEOUT_MS
        assertTrue(coordinator.isActiveFor(TARGET_PACKAGE))
        assertEquals("screen-1", coordinator.currentOwner()?.screenRequestId)

        assertTrue(coordinator.closeScreen("screen-1"))
        assertFalse(coordinator.isActiveFor(TARGET_PACKAGE))
    }

    @Test
    fun lateOpenedForASupersededRequestDoesNotReownTheScreen() {
        var nowMs = 1_000L
        val coordinator = GuardianApprovalCoordinator { nowMs }
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(1L)))
        nowMs += GuardianApprovalCoordinator.LAUNCH_ACK_TIMEOUT_MS
        assertTrue(coordinator.openScreen("screen-2", TARGET_PACKAGE, LifecycleGeneration(1L)))

        assertFalse(coordinator.markOpened("screen-1"))
        assertEquals("screen-2", coordinator.currentOwner()?.screenRequestId)
        assertFalse(coordinator.closeScreen("screen-1"))
        assertTrue(coordinator.isActiveFor(TARGET_PACKAGE))
    }

    @Test
    fun wakeExpiresOnlyALaunchThatIsStillWaitingForAcknowledgement() {
        var nowMs = 1_000L
        val coordinator = GuardianApprovalCoordinator { nowMs }
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(1L)))
        nowMs += GuardianApprovalCoordinator.LAUNCH_ACK_TIMEOUT_MS
        assertFalse(coordinator.expireUnacknowledgedLaunch("other-screen"))
        assertTrue(coordinator.expireUnacknowledgedLaunch("screen-1"))
        assertFalse(coordinator.expireUnacknowledgedLaunch("screen-1"))
        assertNull(coordinator.currentOwner())

        assertTrue(coordinator.openScreen("screen-2", TARGET_PACKAGE, LifecycleGeneration(1L)))
        assertTrue(coordinator.markOpened("screen-2"))
        assertFalse(coordinator.expireUnacknowledgedLaunch("screen-2"))
        assertEquals("screen-2", coordinator.currentOwner()?.screenRequestId)
    }

    @Test
    fun lateOpenedForTheCurrentRequestPromotesItPastTheDeadline() {
        var nowMs = 1_000L
        val coordinator = GuardianApprovalCoordinator { nowMs }
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(1L)))
        nowMs += 3_100L

        assertTrue(coordinator.markOpened("screen-1"))

        assertTrue(coordinator.isActiveFor(TARGET_PACKAGE))
        assertEquals(
            GuardianApprovalCoordinator.ScreenPhase.OPEN,
            coordinator.currentOwner()?.phase
        )
        assertFalse(coordinator.expireUnacknowledgedLaunch("screen-1"))
    }

    @Test
    fun wakeBeforeTheDeadlineKeepsTheLaunchAndReportsTheRemainder() {
        var nowMs = 1_000L
        val coordinator = GuardianApprovalCoordinator { nowMs }
        assertTrue(coordinator.openScreen("screen-1", TARGET_PACKAGE, LifecycleGeneration(1L)))
        nowMs += 1_000L

        assertFalse(coordinator.expireUnacknowledgedLaunch("screen-1"))
        assertEquals("screen-1", coordinator.currentOwner()?.screenRequestId)
        assertEquals(2_000L, coordinator.launchAckRemainingMs("screen-1"))
        assertNull(coordinator.launchAckRemainingMs("other-screen"))
    }

    companion object {
        private const val TARGET_PACKAGE = "neth.iecal.curbox.test.target"
    }
}
