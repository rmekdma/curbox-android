package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt

/**
 * One stored approval that the guardian screen is confirming with the service. Pure value.
 *
 * A screen with no confirmation holds null. Every transition returns a new value and works from
 * any [Phase], so an answer that arrives after the screen gave up waiting still applies. The
 * caller decides which answers belong to this confirmation and supplies new check ids.
 *
 * @property askedConnectionId the service connection that a retry treats as already asked, or
 * null if there is none. [askedOn] sets it. A request that waited for the screen to register is
 * sent without recording it.
 */
internal data class GuardianScreenConfirmation(
    val operationId: String,
    val receipt: GuardianApprovalWorkReceipt,
    val checkId: String,
    val phase: Phase,
    val askedConnectionId: String?
) {
    enum class Phase {
        CHECKING,

        /** The screen offers to check again. */
        FAILED,

        /** Neither waiting nor offering to check again. */
        ANSWERED
    }

    /** True while the screen is checking or offers to check again. */
    val isUnanswered: Boolean get() = phase != Phase.ANSWERED

    /** True only while the check named [checkId] is the one being waited for. */
    fun isChecking(checkId: String): Boolean = phase == Phase.CHECKING && this.checkId == checkId

    fun checkingAgain(newCheckId: String) = copy(checkId = newCheckId, phase = Phase.CHECKING)

    fun failed() = copy(phase = Phase.FAILED)

    fun answered() = copy(phase = Phase.ANSWERED)

    fun askedOn(connectionId: String) = copy(askedConnectionId = connectionId)

    companion object {
        /**
         * The confirmation of a newly stored approval. It keeps the asked connection of
         * [previous], the confirmation this screen held before.
         */
        fun started(
            previous: GuardianScreenConfirmation?,
            operationId: String,
            receipt: GuardianApprovalWorkReceipt,
            checkId: String
        ) = GuardianScreenConfirmation(
            operationId = operationId,
            receipt = receipt,
            checkId = checkId,
            phase = Phase.CHECKING,
            askedConnectionId = previous?.askedConnectionId
        )
    }
}
