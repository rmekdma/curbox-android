package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt

/**
 * Owns the one guardian screen lifecycle and its current confirmation.
 *
 * The screen is Idle (no owner), Launching (requested, Activity has not acknowledged yet), or
 * Open (Activity sent OPENED). A Launching owner that is not acknowledged before its deadline
 * is Idle for every query, so the next denial can launch the screen again. [elapsedRealtimeMs]
 * must be monotonic.
 */
class GuardianApprovalCoordinator(
    private val elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    enum class ScreenPhase {
        LAUNCHING,
        OPEN
    }

    enum class ConfirmationPhase {
        CHECKING,
        OFFERED,
        FINISHED,
        TIMED_OUT
    }

    data class Confirmation(
        val operationId: String,
        val checkId: String,
        val receipt: GuardianApprovalWorkReceipt,
        val phase: ConfirmationPhase,
        val offerId: String? = null
    )

    data class Owner(
        val screenRequestId: String,
        val packageName: String,
        val lifecycleGeneration: LifecycleGeneration,
        val phase: ScreenPhase,
        val ackDeadlineElapsedMs: Long,
        val confirmation: Confirmation? = null
    )

    data class CheckIdentity(
        val screenRequestId: String,
        val operationId: String,
        val checkId: String,
        val lifecycleGeneration: LifecycleGeneration
    )

    private val lock = Any()
    private var owner: Owner? = null

    /**
     * Registers a screen request. With [acknowledged] false the request is Launching and expires
     * after [LAUNCH_ACK_TIMEOUT_MS]; with true the Activity already reported OPENED.
     */
    fun openScreen(
        screenRequestId: String,
        packageName: String,
        lifecycleGeneration: LifecycleGeneration,
        acknowledged: Boolean = false
    ): Boolean {
        if (screenRequestId.isBlank() || packageName.isBlank()) return false
        synchronized(lock) {
            val current = owner
            if (current?.screenRequestId == screenRequestId) {
                if (current.packageName != packageName ||
                    current.lifecycleGeneration != lifecycleGeneration
                ) return false
                if (acknowledged && current.phase == ScreenPhase.LAUNCHING) {
                    owner = current.copy(phase = ScreenPhase.OPEN)
                }
                return true
            }
            owner = Owner(
                screenRequestId = screenRequestId,
                packageName = packageName,
                lifecycleGeneration = lifecycleGeneration,
                phase = if (acknowledged) ScreenPhase.OPEN else ScreenPhase.LAUNCHING,
                ackDeadlineElapsedMs = elapsedRealtimeMs() + LAUNCH_ACK_TIMEOUT_MS
            )
            return true
        }
    }

    /**
     * Promotes a Launching request to Open. A late acknowledgement of the current request still
     * counts after the deadline, as long as nothing replaced it or expired it by wake.
     */
    fun markOpened(screenRequestId: String): Boolean = synchronized(lock) {
        val current = owner ?: return@synchronized false
        if (current.screenRequestId != screenRequestId) return@synchronized false
        if (current.phase == ScreenPhase.LAUNCHING) {
            owner = current.copy(phase = ScreenPhase.OPEN)
        }
        true
    }

    /** The stored request while it still waits for acknowledgement, even past its deadline. */
    fun unacknowledgedOwner(): Owner? = synchronized(lock) {
        owner?.takeIf { it.phase == ScreenPhase.LAUNCHING }
    }

    /**
     * Milliseconds until [screenRequestId] counts as unacknowledged, or null when it is not a
     * stored Launching request.
     */
    fun launchAckRemainingMs(screenRequestId: String): Long? = synchronized(lock) {
        val current = owner ?: return@synchronized null
        if (current.screenRequestId != screenRequestId ||
            current.phase != ScreenPhase.LAUNCHING
        ) return@synchronized null
        (current.ackDeadlineElapsedMs - elapsedRealtimeMs()).coerceAtLeast(0L)
    }

    /**
     * Drops the request when the Activity never acknowledged it by its deadline, even if lazy
     * expiry already hid it from queries. Returns true only for that case, so the caller reports
     * it once. A wake that fires before the deadline leaves the request alone.
     */
    fun expireUnacknowledgedLaunch(screenRequestId: String): Boolean = synchronized(lock) {
        val current = owner ?: return@synchronized false
        if (current.screenRequestId != screenRequestId ||
            current.phase != ScreenPhase.LAUNCHING ||
            elapsedRealtimeMs() < current.ackDeadlineElapsedMs
        ) return@synchronized false
        owner = null
        true
    }

    /** True while a live request, launching or open, exists for [packageName]. */
    fun isActiveFor(packageName: String): Boolean = synchronized(lock) {
        liveOwner()?.packageName == packageName
    }

    fun beginConfirmation(
        screenRequestId: String,
        operationId: String,
        checkId: String,
        receipt: GuardianApprovalWorkReceipt
    ): Boolean = synchronized(lock) {
        val current = liveOwner() ?: return@synchronized false
        if (current.screenRequestId != screenRequestId ||
            operationId.isBlank() || checkId.isBlank()
        ) return@synchronized false
        val previous = current.confirmation
        if (previous != null) {
            if (previous.phase == ConfirmationPhase.CHECKING) return@synchronized false
            if (previous.operationId == operationId && previous.checkId == checkId) {
                return@synchronized false
            }
            if (previous.operationId == operationId && previous.receipt != receipt) {
                return@synchronized false
            }
        }
        owner = current.copy(
            confirmation = Confirmation(
                operationId = operationId,
                checkId = checkId,
                receipt = receipt,
                phase = ConfirmationPhase.CHECKING
            )
        )
        true
    }

    fun retryConfirmation(
        screenRequestId: String,
        operationId: String,
        checkId: String,
        receipt: GuardianApprovalWorkReceipt? = null
    ): Boolean = synchronized(lock) {
        val current = liveOwner() ?: return@synchronized false
        val previous = current.confirmation ?: return@synchronized false
        if (current.screenRequestId != screenRequestId ||
            previous.operationId != operationId ||
            previous.phase == ConfirmationPhase.CHECKING ||
            checkId.isBlank() || checkId == previous.checkId ||
            (receipt != null && previous.receipt != receipt)
        ) return@synchronized false
        owner = current.copy(
            confirmation = previous.copy(
                checkId = checkId,
                phase = ConfirmationPhase.CHECKING,
                offerId = null
            )
        )
        true
    }

    /** Reattaches a live approval receipt after service reconnection or screen re-registration. */
    fun rebindConfirmation(
        screenRequestId: String,
        operationId: String,
        checkId: String,
        receipt: GuardianApprovalWorkReceipt,
        lifecycleGeneration: LifecycleGeneration
    ): Boolean = synchronized(lock) {
        val current = liveOwner() ?: return@synchronized false
        if (current.screenRequestId != screenRequestId ||
            operationId.isBlank() || checkId.isBlank() ||
            current.lifecycleGeneration != lifecycleGeneration
        ) return@synchronized false

        val previous = current.confirmation
        if (previous != null) {
            if (previous.operationId != operationId || previous.receipt != receipt) {
                return@synchronized false
            }
            if (previous.checkId == checkId) return@synchronized false
        }

        owner = current.copy(
            confirmation = Confirmation(
                operationId = operationId,
                checkId = checkId,
                receipt = receipt,
                phase = ConfirmationPhase.CHECKING
            )
        )
        true
    }

    /** Atomically moves an allowed check to its one-shot UI offer state. */
    fun offerConfirmation(identity: CheckIdentity, offerId: String): Boolean = synchronized(lock) {
        val current = liveOwner() ?: return@synchronized false
        val confirmation = current.confirmation ?: return@synchronized false
        if (!matches(current, confirmation, identity) ||
            confirmation.phase != ConfirmationPhase.CHECKING || offerId.isBlank()
        ) return@synchronized false
        owner = current.copy(
            confirmation = confirmation.copy(
                phase = ConfirmationPhase.OFFERED,
                offerId = offerId
            )
        )
        true
    }

    /** Reopens a rejected offer as the same read-only check, without changing its receipt. */
    fun rejectConfirmationOffer(identity: CheckIdentity, offerId: String): Boolean =
        synchronized(lock) {
            val current = liveOwner() ?: return@synchronized false
            val confirmation = current.confirmation ?: return@synchronized false
            if (!matches(current, confirmation, identity) ||
                confirmation.phase != ConfirmationPhase.OFFERED ||
                confirmation.offerId != offerId
            ) return@synchronized false
            owner = current.copy(
                confirmation = confirmation.copy(
                    phase = ConfirmationPhase.CHECKING,
                    offerId = null
                )
            )
            true
        }

    fun timeOutConfirmation(identity: CheckIdentity): Boolean =
        updateConfirmationPhase(identity, ConfirmationPhase.TIMED_OUT)

    fun completeConfirmation(identity: CheckIdentity): Boolean =
        updateConfirmationPhase(identity, ConfirmationPhase.FINISHED)

    fun closeScreen(screenRequestId: String): Boolean = synchronized(lock) {
        val current = owner ?: return@synchronized false
        if (current.screenRequestId != screenRequestId) return@synchronized false
        owner = null
        true
    }

    fun currentOwner(): Owner? = synchronized(lock) { liveOwner() }

    private fun liveOwner(): Owner? {
        val current = owner ?: return null
        return if (current.phase == ScreenPhase.LAUNCHING &&
            elapsedRealtimeMs() >= current.ackDeadlineElapsedMs
        ) null else current
    }

    private fun updateConfirmationPhase(
        identity: CheckIdentity,
        nextPhase: ConfirmationPhase
    ): Boolean = synchronized(lock) {
        val current = liveOwner() ?: return@synchronized false
        val confirmation = current.confirmation ?: return@synchronized false
        if (!matches(current, confirmation, identity) ||
            (confirmation.phase != ConfirmationPhase.CHECKING &&
                confirmation.phase != ConfirmationPhase.OFFERED)
        ) return@synchronized false
        owner = current.copy(confirmation = confirmation.copy(phase = nextPhase))
        true
    }

    private fun matches(
        current: Owner,
        confirmation: Confirmation,
        identity: CheckIdentity
    ): Boolean = current.screenRequestId == identity.screenRequestId &&
        current.lifecycleGeneration == identity.lifecycleGeneration &&
        confirmation.operationId == identity.operationId &&
        confirmation.checkId == identity.checkId

    companion object {
        const val CONFIRMATION_TIMEOUT_MS = 10_000L
        const val LAUNCH_ACK_TIMEOUT_MS = 3_000L
    }
}
