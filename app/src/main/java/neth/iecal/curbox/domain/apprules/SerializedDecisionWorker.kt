package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRuleRestConfig

import java.util.concurrent.atomic.AtomicBoolean
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.TimeTools
import neth.iecal.curbox.utils.UseDayResetTime
import java.util.concurrent.atomic.AtomicInteger

/** The complete rule inputs accepted by one serialized decision worker generation. */
data class RuleRuntimeSnapshot(
    val snapshot: AppRuleSnapshot,
    val resetTime: UseDayResetTime = UseDayResetTime(),
    val useDayGenerationStartedAtMs: Long = 0L,
    val overrideState: AppRuleOverrideState = AppRuleOverrideState(),
    val launchablePackages: Set<String> = emptySet(),
    val evidencePolicy: ForegroundEvidencePolicySnapshot = ForegroundEvidencePolicySnapshot(),
    val usageTrackingDecision: AppUsageTrackingDecision = AppUsageTrackingPolicy.decide(
        statisticsTrackingEnabled = true,
        hasActiveTimeBasedRules = true
    )
) {
    init {
        require(useDayGenerationStartedAtMs >= 0L) {
            "use-day generation must not be negative"
        }
    }
}

/** Runtime plus the source-owned revision that made it current. */
data class AcceptedRuleRuntimeSnapshot(
    val runtime: RuleRuntimeSnapshot,
    val runtimeRevision: RuntimeRevision
)

/** A refresh publication carries its revision and complete candidate atomically. */
data class RuntimePublication(
    val runtimeRevision: RuntimeRevision,
    val candidateRuntime: RuleRuntimeSnapshot
)

/** Immutable value handed from an observation adapter to the worker queue. */
data class DecisionRequest(
    val sourceOrderIdentity: SourceOrderIdentity,
    val lifecycleGeneration: LifecycleGeneration,
    val reason: ObservationKind,
    val observation: ForegroundFacts,
    val runtimePublication: RuntimePublication? = null,
    val guardianShowing: Boolean = false
)

/** A passive check of the app covered by the current approval screen. */
data class GuardianDismissalRequest(
    val screenRequestId: String,
    val packageName: String,
    val lifecycleGeneration: LifecycleGeneration,
    val capturedAtWallMs: Long,
    val capturedAtElapsedMs: Long
)

/** An explicit guardian-target check that does not claim the app is visible. */
data class GuardianApprovalEvaluationRequest(
    val sourceOrderIdentity: SourceOrderIdentity,
    val lifecycleGeneration: LifecycleGeneration,
    val screenRequestId: String,
    val operationId: String,
    val checkId: String,
    val packageName: String,
    val approvalReceipt: GuardianApprovalWorkReceipt,
    val capturedAtWallMs: Long,
    val capturedAtElapsedMs: Long
) {
    init {
        require(screenRequestId.isNotBlank()) { "approval check must name its screen request" }
        require(operationId.isNotBlank()) { "approval check must name its grant operation" }
        require(checkId.isNotBlank()) { "approval check must name its check attempt" }
        require(packageName.isNotBlank()) { "approval check must name its target package" }
        require(capturedAtWallMs >= 0L) { "wall time must not be negative" }
        require(capturedAtElapsedMs >= 0L) { "elapsed time must not be negative" }
    }
}

enum class GuardianApprovalConfirmationState {
    REFLECTED,
    SUPERSEDED,
    UNCONFIRMED
}

enum class GuardianApprovalEvaluationStatus {
    COMPLETED,
    FAILED
}

enum class SubmissionResult {
    ACCEPTED,
    REJECTED_NOT_READY,
    REJECTED_STALE,
    REJECTED_OVERLAP
}

/** The only result collaborator exposed by the worker. */
interface DecisionOutcomeSink {
    fun publish(outcome: DecisionOutcome)
}

data class PackageDecision(
    val packageName: String,
    val evaluation: AppRulesEvaluation,
    /** Names from the same accepted snapshot used to produce [evaluation]. */
    val denyingRuleNames: Map<String, String>
) {
    val isAllowed: Boolean
        get() = evaluation.isAllowed

    val denyingRuleIds: List<String>
        get() = evaluation.denyingRules.map { it.ruleId }

    init {
        require(packageName.isNotBlank()) { "package decision must name a package" }
        val expectedDenialIds = evaluation.denyingRules.map { it.ruleId }.toSet()
        require(denyingRuleNames.keys == expectedDenialIds) {
            "package decision must include names for exactly its denying rules"
        }
    }
}

enum class CommitStatus {
    NOT_REQUIRED,
    COMMITTED,
    FAILED,
    RECOVERY_REQUIRED
}

enum class PublicationStatus {
    PUBLISHED,
    DEFERRED,
    DROPPED_STALE,
    RECOVERABLE_FAILURE
}

sealed class DecisionOutcome {
    data class EnforcementOutcome(
        val sourceOrderIdentity: SourceOrderIdentity,
        val lifecycleGeneration: LifecycleGeneration,
        val acceptedRuntimeRevision: RuntimeRevision,
        val packageDecisions: List<PackageDecision>,
        val commitStatus: CommitStatus,
        val followUp: FollowUpKind,
        val publicationStatus: PublicationStatus,
        /** Window facts behind this decision. The block overlay lifts from these. */
        val windowView: ForegroundWindowView = ForegroundWindowView.UNOBSERVED
    ) : DecisionOutcome()

    data class EvaluationReady(
        val request: DecisionRequest,
        val accepted: AcceptedRuleRuntimeSnapshot,
        val packageName: String,
        val evaluation: AppRulesEvaluation
    ) : DecisionOutcome()

    data class GuardianApprovalEvaluationReady(
        val request: GuardianApprovalEvaluationRequest,
        val acceptedRuntimeRevision: RuntimeRevision,
        val status: GuardianApprovalEvaluationStatus,
        val evaluationZoneId: String,
        val validUntilWallClockMs: Long,
        val confirmationState: GuardianApprovalConfirmationState? = null,
        val evaluation: AppRulesEvaluation? = null,
        val denyingRuleNames: Map<String, String> = emptyMap()
    ) : DecisionOutcome()

    data class RecheckPlanReady(
        val update: RecheckPlanUpdate
    ) : DecisionOutcome()

    data class RestBoundaryReady(
        val lifecycleGeneration: LifecycleGeneration,
        val runtimeRevision: RuntimeRevision,
        val dueAtWallMs: Long?
    ) : DecisionOutcome()

    data class GuardianDismissalReady(
        val request: GuardianDismissalRequest,
        val runtimeRevision: RuntimeRevision,
        val allowed: Boolean,
        val nextCheckAtMs: Long?,
        val zoneId: String
    ) : DecisionOutcome()

    data class UsageResetFinished(
        val request: UsageResetRequest,
        val succeeded: Boolean
    ) : DecisionOutcome()

    data class SettlementFinished(
        val request: SettlementRequest,
        val succeeded: Boolean,
        val result: RolloverCoordinatorResult? = null
    ) : DecisionOutcome()
}

data class SettlementRequest(
    val wallClockMs: Long,
    val requestId: String = java.util.UUID.randomUUID().toString()
)


/** Worker-owned boundary derivation handed to the scheduler adapter as immutable values. */
data class RecheckPlanUpdate(
    val sourceOrderIdentity: SourceOrderIdentity,
    val lifecycleGeneration: LifecycleGeneration,
    val acceptedRuntimeRevision: RuntimeRevision,
    val packageName: String,
    val plan: AppRuleRecheckPlan?,
    /** Identity of the boundary being cancelled, when this update removes an existing plan. */
    val expectedRegistrationSourceOrderIdentity: SourceOrderIdentity? = null
)

enum class StopReason {
    DESTROY,
    REPLACEMENT
}

sealed class StopRequest {
    abstract val requestedAtElapsedMs: Long
    abstract val reason: StopReason
    abstract val lifecycleGeneration: LifecycleGeneration
}

data class RecoveryOnlyStop(
    override val requestedAtElapsedMs: Long,
    override val reason: StopReason,
    override val lifecycleGeneration: LifecycleGeneration
) : StopRequest() {
    init {
        require(requestedAtElapsedMs >= 0L) { "elapsed time must not be negative" }
    }
}

/** One absolute elapsed-time endpoint shared by every candidate drain stage. */
data class TotalDrainDeadline(
    val elapsedRealtimeMs: Long
) {
    init {
        require(elapsedRealtimeMs >= 0L) { "drain deadline must not be negative" }
    }
}

/** Candidate-only drain mode. Production remains recovery-only until D6 selects a budget. */
data class DeadlineDrainStop(
    override val requestedAtElapsedMs: Long,
    val deadline: TotalDrainDeadline,
    override val reason: StopReason,
    override val lifecycleGeneration: LifecycleGeneration
) : StopRequest() {
    init {
        require(requestedAtElapsedMs >= 0L) { "elapsed time must not be negative" }
        require(deadline.elapsedRealtimeMs >= requestedAtElapsedMs) {
            "drain deadline must not precede stop request"
        }
    }
}

sealed class DrainResult {
    data class RecoveryOnly(
        val remainingWork: Boolean,
        val durableRecoveryRequired: Boolean
    ) : DrainResult()

    data class DeadlineDrain(
        val completed: Boolean,
        val timedOut: Boolean,
        val remainingWork: Boolean,
        val durableRecoveryRequired: Boolean,
        val completedAtElapsedMs: Long
    ) : DrainResult()
}

/** Internal measurement of queued and currently executing worker work. */
internal data class WorkerDrainSnapshot(
    val queuedWork: Int,
    val inFlightWork: Int,
    val inFlightDurableWork: Int
) {
    val hasWork: Boolean
        get() = queuedWork > 0 || inFlightWork > 0
}

/**
 * Owns the complete happy-path ordering for foreground rule decisions.
 *
 * The public handoff contains values only. Persistence, the use-day clock and the session ledger
 * stay implementation details of this serialized owner.
 */
class SerializedDecisionWorker internal constructor(
    lifecycleGeneration: LifecycleGeneration,
    acceptedRuntime: AcceptedRuleRuntimeSnapshot,
    private val repository: CurrentUseDaySessionRepository,
    private val outcomeSink: DecisionOutcomeSink,
    private val usageResetRepository: UsageResetRepository,
    private val workerScope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val elapsedRealtimeMs: () -> Long = {
        System.nanoTime() / 1_000_000L
    },
    private val onNonFatalError: (Throwable) -> Unit = {},
    private val onRequestCancellation: ((CancellationException) -> Unit)? = null,
    private val enforcement: AppRuleEnforcement = AppRuleEnforcement(repository),
    private val coordinator: AppRuleRolloverCoordinator? = null,
    private val restStore: RestCycleStore = RestCycleStore.None,
    /**
     * False for a worker that takes over from an earlier one. It then closes the sessions left
     * open before it stores anything. The first worker of a connection must not: its first work
     * comes after the usage tracker handed over, and a row the tracker left open then belongs to
     * a usage reset still in flight.
     */
    firstWorkerOfConnection: Boolean
) {
    private sealed interface Work {
        data class Decision(val request: DecisionRequest) : Work

        data class GuardianApproval(val request: GuardianApprovalEvaluationRequest) : Work

        data class GuardianDismissal(val request: GuardianDismissalRequest) : Work

        data class UsageReset(
            val request: UsageResetRequest,
            val resetAtElapsedMs: Long
        ) : Work

        data class Settlement(
            val request: SettlementRequest
        ) : Work
    }

    private val accepting = AtomicBoolean(true)
    /** True once the owner has called [stop]. A dead worker without it ended on its own. */
    @Volatile
    internal var stopRequested = false
        private set
    private val requests = Channel<Work>(Channel.UNLIMITED)
    private val queuedWorkCount = AtomicInteger(0)
    private val inFlightWorkCount = AtomicInteger(0)
    private val inFlightDurableWorkCount = AtomicInteger(0)
    private val drainMonitor = Object()
    private val stateLock = Any()
    private val pendingUsageResetPackages = mutableSetOf<String>()
    private val wallClockBoundaries = mutableMapOf<String, Long>()
    private val boundarySourceOrderIdentities = mutableMapOf<String, SourceOrderIdentity>()
    private var currentLifecycleGeneration = lifecycleGeneration
    @Volatile private var currentAcceptedRuntime = acceptedRuntime
    private var evidenceModule = ForegroundEvidenceModule()
    private var presenceEvidence = ForegroundPresenceEvidence()
    private val sessionPersistence = SerializedForegroundSessionPersistence(
        repository,
        mayHaveSessionsLeftOpen = !firstWorkerOfConnection
    )
    private val restCycles = RestCycleTracker()
    private val restStoreSession = restStore.beginSession()
    private var restRestored = false
    private var hasStoredRest = false
    private var lastRestElapsed: Long? = null
    private var lastSavedRest: RestCycleSnapshot? = null

    private fun recordRest(configs: Map<String, AppRuleRestConfig>, modes: Map<String, Boolean?>, elapsed: Long, wall: Long, suspended: Set<String> = emptySet()) {
        if (lastRestElapsed?.let { elapsed < it } == true) return
        if (!restRestored) {
            try {
                restStore.load(restStoreSession)?.let {
                    lastSavedRest = it
                    hasStoredRest = it.cycles.isNotEmpty()
                    restCycles.restore(it, configs, wall, elapsed)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                reportNonFatal(error)
            }
            restRestored = true
        }
        restCycles.observe(configs, modes, elapsed, suspended)
        lastRestElapsed = elapsed
        val snapshot = restCycles.snapshot(wall)
        if ((!hasStoredRest && snapshot.cycles.isEmpty()) || snapshot == lastSavedRest) return
        try {
            restStore.save(restStoreSession, snapshot)
            lastSavedRest = snapshot
            hasStoredRest = snapshot.cycles.isNotEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }
    private var restBoundaryPublished = false
    private val workerJob: Job = workerScope.launch {
        try {
            for (work in requests) {
                inFlightWorkCount.incrementAndGet()
                inFlightDurableWorkCount.incrementAndGet()
                queuedWorkCount.decrementAndGet()
                try {
                    when (work) {
                        is Work.Decision -> process(work.request)
                        is Work.GuardianApproval -> processGuardianApproval(work.request)
                        is Work.GuardianDismissal -> processGuardianDismissal(work.request)
                        is Work.UsageReset -> processUsageReset(work)
                        is Work.Settlement -> processSettlement(work)
                    }
                } catch (error: CancellationException) {
                    accepting.set(false)
                    requests.close()
                    throw error
                } catch (error: Throwable) {
                    reportNonFatal(error)
                } finally {
                    inFlightDurableWorkCount.decrementAndGet()
                    inFlightWorkCount.decrementAndGet()
                    synchronized(drainMonitor) {
                        drainMonitor.notifyAll()
                    }
                }
            }
        } finally {
            discardQueuedWork()
            accepting.set(false)
            synchronized(drainMonitor) {
                drainMonitor.notifyAll()
            }
        }
    }

    /** Nonblocking value handoff from the accessibility callback. */
    fun submit(request: DecisionRequest): SubmissionResult {
        if (!accepting.get()) return SubmissionResult.REJECTED_NOT_READY
        synchronized(stateLock) {
            if (!accepting.get() || !workerJob.isActive) {
                accepting.set(false)
                return SubmissionResult.REJECTED_NOT_READY
            }
            if (request.lifecycleGeneration != currentLifecycleGeneration) {
                return SubmissionResult.REJECTED_STALE
            }
            queuedWorkCount.incrementAndGet()
            return if (requests.trySend(Work.Decision(request)).isSuccess) {
                SubmissionResult.ACCEPTED
            } else {
                queuedWorkCount.decrementAndGet()
                SubmissionResult.REJECTED_NOT_READY
            }
        }
    }

    /** Queues a target-only rule check behind settings publications in this worker. */
    fun submitGuardianApprovalEvaluation(
        request: GuardianApprovalEvaluationRequest
    ): SubmissionResult = submitGuardianWork(
        request.lifecycleGeneration, Work.GuardianApproval(request)
    )

    fun submitGuardianDismissal(request: GuardianDismissalRequest): SubmissionResult =
        submitGuardianWork(request.lifecycleGeneration, Work.GuardianDismissal(request))

    private fun submitGuardianWork(
        lifecycleGeneration: LifecycleGeneration,
        work: Work
    ): SubmissionResult = synchronized(stateLock) {
        if (!accepting.get() || !workerJob.isActive) {
            accepting.set(false)
            return@synchronized SubmissionResult.REJECTED_NOT_READY
        }
        if (lifecycleGeneration != currentLifecycleGeneration) {
            return@synchronized SubmissionResult.REJECTED_STALE
        }
        queuedWorkCount.incrementAndGet()
        if (requests.trySend(work).isSuccess) {
            SubmissionResult.ACCEPTED
        } else {
            queuedWorkCount.decrementAndGet()
            SubmissionResult.REJECTED_NOT_READY
        }
    }

    /** Enqueues a usage reset behind all earlier foreground work owned by this worker. */
    internal fun submitUsageReset(
        request: UsageResetRequest,
        resetAtElapsedMs: Long
    ): SubmissionResult = synchronized(stateLock) {
        if (!accepting.get() || !workerJob.isActive) {
            accepting.set(false)
            return@synchronized SubmissionResult.REJECTED_NOT_READY
        }
        if (UsageResetCommandPolicy.hasPendingOverlap(
                request.packageNames,
                pendingUsageResetPackages
            )
        ) {
            return@synchronized SubmissionResult.REJECTED_OVERLAP
        }
        pendingUsageResetPackages += request.packageNames
        queuedWorkCount.incrementAndGet()
        if (requests.trySend(Work.UsageReset(request, resetAtElapsedMs)).isSuccess) {
            SubmissionResult.ACCEPTED
        } else {
            queuedWorkCount.decrementAndGet()
            pendingUsageResetPackages.removeAll(request.packageNames)
            SubmissionResult.REJECTED_NOT_READY
        }
    }

    /** Enqueues a day rollover settlement behind earlier foreground work owned by this worker. */
    internal fun submitSettlement(
        request: SettlementRequest
    ): SubmissionResult = synchronized(stateLock) {
        if (!accepting.get() || !workerJob.isActive) {
            accepting.set(false)
            return@synchronized SubmissionResult.REJECTED_NOT_READY
        }
        queuedWorkCount.incrementAndGet()
        if (requests.trySend(Work.Settlement(request)).isSuccess) {
            SubmissionResult.ACCEPTED
        } else {
            queuedWorkCount.decrementAndGet()
            SubmissionResult.REJECTED_NOT_READY
        }
    }


    /**
     * Installs a new connection generation. The lifecycle owner supplies both typed values; the
     * worker never allocates or numerically compares either ordering domain.
     */
    internal fun beginLifecycle(
        lifecycleGeneration: LifecycleGeneration,
        acceptedRuntime: AcceptedRuleRuntimeSnapshot
    ) {
        synchronized(stateLock) {
            currentLifecycleGeneration = lifecycleGeneration
            currentAcceptedRuntime = acceptedRuntime
            evidenceModule = ForegroundEvidenceModule()
            presenceEvidence = ForegroundPresenceEvidence()
            sessionPersistence.clear()
            wallClockBoundaries.clear()
            boundarySourceOrderIdentities.clear()
            accepting.set(workerJob.isActive)
        }
    }

    /** True only while this worker can still consume queued foreground work. */
    internal fun isReadyForSubmission(): Boolean =
        accepting.get() && workerJob.isActive

    internal fun drainSnapshot(): WorkerDrainSnapshot = WorkerDrainSnapshot(
        queuedWork = queuedWorkCount.get(),
        inFlightWork = inFlightWorkCount.get(),
        inFlightDurableWork = inFlightDurableWorkCount.get()
    )

    /** Production currently uses recovery-only stop; it invalidates publication immediately. */
    fun stop(request: RecoveryOnlyStop): DrainResult.RecoveryOnly {
        invalidateForStop(request)
        val snapshot = drainSnapshot()
        workerJob.cancel()
        return DrainResult.RecoveryOnly(
            remainingWork = snapshot.hasWork,
            durableRecoveryRequired = snapshot.hasWork
        )
    }

    /**
     * Candidate measurement path. It waits against one absolute endpoint, then cancels any
     * remaining worker work. It is deliberately not used by the production lifecycle yet.
     */
    fun stop(request: DeadlineDrainStop): DrainResult.DeadlineDrain {
        invalidateForStop(request)
        val completed = awaitWorkUntil(request.deadline)
        val completedAt = elapsedRealtimeMs().coerceAtLeast(request.requestedAtElapsedMs)
        // Capture durable recovery before cancellation cleanup can decrement the counters or
        // close the channel. The timeout result is the handoff record for the next process.
        val snapshotAtDeadline = drainSnapshot()
        if (!completed) {
            workerJob.cancel()
        }
        return DrainResult.DeadlineDrain(
            completed = completed,
            timedOut = !completed,
            remainingWork = snapshotAtDeadline.hasWork,
            durableRecoveryRequired = snapshotAtDeadline.hasWork,
            completedAtElapsedMs = completedAt
        )
    }

    private fun invalidateForStop(request: StopRequest) {
        stopRequested = true
        accepting.set(false)
        synchronized(stateLock) {
            currentLifecycleGeneration = request.lifecycleGeneration
            wallClockBoundaries.clear()
            boundarySourceOrderIdentities.clear()
        }
        requests.close()
    }

    private fun discardQueuedWork() {
        while (requests.tryReceive().isSuccess) {
            queuedWorkCount.decrementAndGet()
        }
        synchronized(stateLock) {
            pendingUsageResetPackages.clear()
        }
    }

    private fun awaitWorkUntil(deadline: TotalDrainDeadline): Boolean {
        synchronized(drainMonitor) {
            while (drainSnapshot().hasWork) {
                val remainingMs = deadline.elapsedRealtimeMs - elapsedRealtimeMs()
                if (remainingMs <= 0L) return false
                try {
                    drainMonitor.wait(remainingMs.coerceAtMost(50L))
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return elapsedRealtimeMs() <= deadline.elapsedRealtimeMs
    }

    private suspend fun process(request: DecisionRequest) {
        val accepted = acceptRuntimePublication(request) ?: return
        if (!isCurrent(request, accepted)) return

        val evidence = evidenceModule.classify(
            facts = request.observation,
            policy = accepted.runtime.evidencePolicy
        )
        presenceEvidence = presenceEvidence.after(request.observation)
        if (!isCurrent(request, accepted)) return
        if (request.runtimePublication == null) {
            observeRest(accepted, request.observation, evidence, request.guardianShowing)
            publishRestBoundary(accepted, request.lifecycleGeneration, request.observation.capturedAtWallMs)
        }

        val evaluable = evidence.outcomes.filter { outcome ->
            outcome.packageName != null && (
                outcome.decisionPermission == DecisionPermission.EVALUATE ||
                    outcome.decisionPermission == DecisionPermission.EVALUATE_FAIL_CLOSED
                )
        }
        val visiblePackages = evidence.outcomes
            .filterIsInstance<ForegroundEvidenceOutcome.Visible>()
            .filter { it.sessionEffect == SessionEvidenceEffect.RENEW }
            .mapTo(LinkedHashSet()) { it.packageName }
        val endsVisibility = evidence.outcomes.any {
            it is ForegroundEvidenceOutcome.NotVisible &&
                it.sessionEffect == SessionEvidenceEffect.END_WITHOUT_RENEWAL
        }
        val shouldReconcile = visiblePackages.isNotEmpty() || endsVisibility
        val commitStatus = if (shouldReconcile) {
            val reconciled = sessionPersistence.reconcile(
                visiblePackages = visiblePackages,
                nowWallMs = request.observation.capturedAtWallMs,
                nowElapsedMs = request.observation.capturedAtElapsedMs,
                runtime = accepted.runtime
            )
            if (reconciled) {
                CommitStatus.COMMITTED
            } else {
                CommitStatus.FAILED
            }
        } else {
            closeSessionsLeftOpen(request.observation.capturedAtWallMs, accepted.runtime)
            endDepartedSessions(request.observation, accepted.runtime)
        }
        // A failed departure save keeps publishing: the block overlay lifts from this outcome.
        if (shouldReconcile && commitStatus != CommitStatus.COMMITTED) return
        if (!isCurrent(request, accepted)) return

        evidence.outcomes
            .filterIsInstance<ForegroundEvidenceOutcome.NotVisible>()
            .forEach { outcome ->
                if (!isCurrent(request, accepted)) return
                publishRecheckCancellation(
                    request = request,
                    accepted = accepted,
                    packageName = outcome.packageName
                )
            }

        if (evaluable.isEmpty()) {
            if (isCurrent(request, accepted)) {
                publish(
                    request = request,
                    accepted = accepted,
                    packageDecisions = emptyList(),
                    commitStatus = commitStatus,
                    followUp = evidence.outcomes.firstOrNull()?.followUp
                        ?: FollowUpKind.NONE,
                    publicationStatus = if (evidence.outcomes.isEmpty()) {
                        PublicationStatus.PUBLISHED
                    } else {
                        PublicationStatus.DEFERRED
                    },
                    windowView = ForegroundWindowView.from(request.observation)
                )
            }
            return
        }

        val calculator = ConfigurableUseDayCalculator(resetTime = accepted.runtime.resetTime)
        val useDayId = calculator.idAt(request.observation.capturedAtWallMs)
        val decisions = mutableListOf<PackageDecision>()
        val rulesById = accepted.runtime.snapshot.appRules.associateBy { it.id }
        for (outcome in evaluable) {
            val packageName = outcome.packageName ?: continue
            if (!isCurrent(request, accepted)) return
            val evaluation = when (val result = evaluateRequestSafely(
                    snapshot = accepted.runtime.snapshot,
                    packageName = packageName,
                    useDayId = useDayId,
                    nowMs = request.observation.capturedAtWallMs,
                    calculator = calculator,
                    useDayGenerationStartedAtMs = accepted.runtime.useDayGenerationStartedAtMs,
                    availablePackages = accepted.runtime.launchablePackages,
                    essentialExcludedPackages = accepted.runtime.evidencePolicy.essentialPackages,
                    overrides = accepted.runtime.overrideState
                )) {
                null -> return
                is SafeAppRuleEvaluationResult.Success -> result.evaluation
                SafeAppRuleEvaluationResult.RecoverableFailure -> {
                    if (outcome.decisionPermission != DecisionPermission.EVALUATE_FAIL_CLOSED) {
                        return
                    }
                    failClosedEvaluation(
                        snapshot = accepted.runtime.snapshot,
                        packageName = packageName,
                        useDayId = useDayId,
                        nowMs = request.observation.capturedAtWallMs,
                        calculator = calculator,
                        useDayGenerationStartedAtMs = accepted.runtime.useDayGenerationStartedAtMs,
                        availablePackages = accepted.runtime.launchablePackages,
                        essentialPackages = accepted.runtime.evidencePolicy.essentialPackages,
                        overrides = accepted.runtime.overrideState
                    )
                }
            }
            if (!isCurrent(request, accepted)) return
            try {
                runInterruptible {
                    outcomeSink.publish(
                        DecisionOutcome.EvaluationReady(
                            request = request,
                            accepted = accepted,
                            packageName = packageName,
                            evaluation = evaluation
                        )
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                reportNonFatal(error)
            }
            if (!isCurrent(request, accepted)) return

            decisions += PackageDecision(
                packageName = packageName,
                evaluation = evaluation,
                denyingRuleNames = evaluation.denyingRules.associate { denial ->
                    denial.ruleId to (rulesById[denial.ruleId]?.name?.takeIf(String::isNotBlank) ?: denial.ruleId)
                }
            )
        }
        if (!isCurrent(request, accepted)) return
        decisions.forEach { decision ->
            if (!isCurrent(request, accepted)) return
            publishRecheckPlan(
                request = request,
                accepted = accepted,
                packageName = decision.packageName,
                evaluation = decision.evaluation,
                useDayId = useDayId,
                calculator = calculator
            )
        }
        if (!isCurrent(request, accepted)) return
        publish(
            request = request,
            accepted = accepted,
            packageDecisions = decisions,
            commitStatus = commitStatus,
            followUp = evaluable.firstOrNull()?.followUp ?: FollowUpKind.NONE,
            windowView = ForegroundWindowView.from(request.observation),
            publicationStatus = PublicationStatus.PUBLISHED
        )
    }

    /** A failure is only reported: the row stays open and the next work tries again. */
    private suspend fun closeSessionsLeftOpen(nowWallMs: Long, runtime: RuleRuntimeSnapshot) {
        try {
            sessionPersistence.closeSessionsLeftOpen(nowWallMs, runtime)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    /**
     * Ends the sessions of apps proven gone when nothing else reconciles, for example on Home,
     * where the launcher gives no verdict. "No verdict" alone never ends a session.
     */
    private suspend fun endDepartedSessions(
        facts: ForegroundFacts,
        runtime: RuleRuntimeSnapshot
    ): CommitStatus {
        // The view reads the lock latched after wake as unlocked, which is only right for covers.
        if (facts.displayState != DisplayState.UNLOCKED) return CommitStatus.NOT_REQUIRED
        val departed = sessionPersistence.trackedPackages().filter(presenceEvidence::provesGone)
        if (departed.isEmpty()) return CommitStatus.NOT_REQUIRED
        val committed = try {
            sessionPersistence.reconcile(
                visiblePackages = sessionPersistence.shownPackages() - departed.toSet(),
                nowWallMs = facts.capturedAtWallMs,
                nowElapsedMs = facts.capturedAtElapsedMs,
                runtime = runtime
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
            false
        }
        return if (committed) CommitStatus.COMMITTED else CommitStatus.FAILED
    }

    private suspend fun processGuardianDismissal(request: GuardianDismissalRequest) {
        val accepted = synchronized(stateLock) {
            if (!accepting.get() || request.lifecycleGeneration != currentLifecycleGeneration) return
            currentAcceptedRuntime
        }
        val runtime = accepted.runtime
        closeSessionsLeftOpen(request.capturedAtWallMs, runtime)
        observeGuardianRest(accepted, request.capturedAtElapsedMs, request.capturedAtWallMs)
        publishRestBoundary(accepted, request.lifecycleGeneration, request.capturedAtWallMs)
        val calculator = ConfigurableUseDayCalculator(resetTime = runtime.resetTime)
        val useDayId = calculator.idAt(request.capturedAtWallMs)
        val result = evaluateRequestSafely(
            snapshot = runtime.snapshot,
            packageName = request.packageName,
            useDayId = useDayId,
            nowMs = request.capturedAtWallMs,
            calculator = calculator,
            useDayGenerationStartedAtMs = runtime.useDayGenerationStartedAtMs,
            availablePackages = runtime.launchablePackages,
            essentialExcludedPackages = runtime.evidencePolicy.essentialPackages,
            overrides = runtime.overrideState
        )
        val evaluation = (result as? SafeAppRuleEvaluationResult.Success)?.evaluation
        val nextCheckAtMs = if (evaluation == null) {
            request.capturedAtWallMs + 1_000L
        } else {
            AppRuleRecheckPlanner.nextPlan(
                snapshot = runtime.snapshot,
                evaluation = evaluation,
                overrideState = runtime.overrideState,
                useDayId = useDayId,
                nowMs = request.capturedAtWallMs,
                useDayGenerationStartedAtMs = runtime.useDayGenerationStartedAtMs,
                zone = calculator.zone,
                useDayCalculator = calculator
            )?.dueAtWallClockMs
        }
        outcomeSink.publish(
            DecisionOutcome.GuardianDismissalReady(
                request, accepted.runtimeRevision, evaluation?.isAllowed == true,
                nextCheckAtMs, calculator.zone.id
            )
        )
    }

    private suspend fun processGuardianApproval(request: GuardianApprovalEvaluationRequest) {
        val accepted = synchronized(stateLock) {
            if (!accepting.get() || request.lifecycleGeneration != currentLifecycleGeneration) {
                return
            }
            currentAcceptedRuntime
        }
        if (!isCurrentGuardianApproval(request, accepted)) return
        observeGuardianRest(accepted, request.capturedAtElapsedMs, request.capturedAtWallMs)
        publishRestBoundary(accepted, request.lifecycleGeneration, request.capturedAtWallMs)

        val committed = sessionPersistence.reconcile(
            visiblePackages = emptySet(),
            nowWallMs = request.capturedAtWallMs,
            nowElapsedMs = request.capturedAtElapsedMs,
            runtime = accepted.runtime
        )
        if (!committed) {
            publishFailedGuardianApprovalEvaluation(
                request = request,
                accepted = accepted
            )
            return
        }
        if (!isCurrentGuardianApproval(request, accepted)) return

        val calculator = ConfigurableUseDayCalculator(resetTime = accepted.runtime.resetTime)
        val useDayId = calculator.idAt(request.capturedAtWallMs)
        val evaluation = when (val result = evaluateRequestSafely(
            snapshot = accepted.runtime.snapshot,
            packageName = request.packageName,
            useDayId = useDayId,
            nowMs = request.capturedAtWallMs,
            calculator = calculator,
            useDayGenerationStartedAtMs = accepted.runtime.useDayGenerationStartedAtMs,
            availablePackages = accepted.runtime.launchablePackages,
            essentialExcludedPackages = accepted.runtime.evidencePolicy.essentialPackages,
            overrides = accepted.runtime.overrideState
        )) {
            null -> return
            is SafeAppRuleEvaluationResult.Success -> result.evaluation
            SafeAppRuleEvaluationResult.RecoverableFailure -> {
                publishFailedGuardianApprovalEvaluation(
                    request = request,
                    accepted = accepted
                )
                return
            }
        }
        if (!isCurrentGuardianApproval(request, accepted)) return

        val confirmationState = resolveGuardianApprovalConfirmationState(
            request = request,
            runtime = accepted.runtime,
            currentUseDayId = useDayId
        )
        val validUntilWallClockMs = AppRuleRecheckPlanner.nextPlan(
            snapshot = accepted.runtime.snapshot,
            evaluation = evaluation,
            overrideState = accepted.runtime.overrideState,
            useDayId = useDayId,
            nowMs = request.capturedAtWallMs,
            useDayGenerationStartedAtMs = accepted.runtime.useDayGenerationStartedAtMs,
            zone = calculator.zone,
            useDayCalculator = calculator
        )?.dueAtWallClockMs ?: Long.MAX_VALUE
        publishCompletedGuardianApprovalEvaluation(
            request = request,
            accepted = accepted,
            evaluationZoneId = calculator.zone.id,
            validUntilWallClockMs = validUntilWallClockMs,
            confirmationState = confirmationState,
            evaluation = evaluation
        )
    }

    private fun resolveGuardianApprovalConfirmationState(
        request: GuardianApprovalEvaluationRequest,
        runtime: RuleRuntimeSnapshot,
        currentUseDayId: String
    ): GuardianApprovalConfirmationState {
        val receipt = request.approvalReceipt
        if (receipt.useDayId != currentUseDayId ||
            receipt.useDayGenerationStartedAtMs != runtime.useDayGenerationStartedAtMs
        ) return GuardianApprovalConfirmationState.SUPERSEDED

        val currentRule = runtime.snapshot.appRules.firstOrNull { it.id == receipt.ruleId }
        val effectWasInvalidated = when (receipt) {
            is GuardianApprovalWorkReceipt.Grant -> currentRule == null ||
                !currentRule.isActive ||
                !currentRule.guardianExtraTimeAllowed
            is GuardianApprovalWorkReceipt.RuleSkip -> currentRule == null || !currentRule.isActive
        }
        if (effectWasInvalidated) return GuardianApprovalConfirmationState.SUPERSEDED

        return if (receipt.isPresentIn(
                state = runtime.overrideState,
                currentUseDayId = currentUseDayId,
                currentUseDayGenerationStartedAtMs = runtime.useDayGenerationStartedAtMs
            )
        ) {
            GuardianApprovalConfirmationState.REFLECTED
        } else {
            GuardianApprovalConfirmationState.UNCONFIRMED
        }
    }

    private suspend fun publishCompletedGuardianApprovalEvaluation(
        request: GuardianApprovalEvaluationRequest,
        accepted: AcceptedRuleRuntimeSnapshot,
        evaluationZoneId: String,
        validUntilWallClockMs: Long,
        confirmationState: GuardianApprovalConfirmationState,
        evaluation: AppRulesEvaluation
    ) {
        if (!isCurrentGuardianApproval(request, accepted)) return
        val rulesById = accepted.runtime.snapshot.appRules.associateBy { it.id }
        val denyingRuleNames = evaluation.denyingRules.associate { denial ->
            denial.ruleId to (
                rulesById[denial.ruleId]?.name?.takeIf(String::isNotBlank) ?: denial.ruleId
            )
        }
        try {
            runInterruptible {
                outcomeSink.publish(
                    DecisionOutcome.GuardianApprovalEvaluationReady(
                        request = request,
                        acceptedRuntimeRevision = accepted.runtimeRevision,
                        status = GuardianApprovalEvaluationStatus.COMPLETED,
                        evaluationZoneId = evaluationZoneId,
                        validUntilWallClockMs = validUntilWallClockMs,
                        confirmationState = confirmationState,
                        evaluation = evaluation,
                        denyingRuleNames = denyingRuleNames
                    )
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    private suspend fun publishFailedGuardianApprovalEvaluation(
        request: GuardianApprovalEvaluationRequest,
        accepted: AcceptedRuleRuntimeSnapshot
    ) {
        if (!isCurrentGuardianApproval(request, accepted)) return
        try {
            runInterruptible {
                outcomeSink.publish(
                    DecisionOutcome.GuardianApprovalEvaluationReady(
                        request = request,
                        acceptedRuntimeRevision = accepted.runtimeRevision,
                        status = GuardianApprovalEvaluationStatus.FAILED,
                        evaluationZoneId = "",
                        validUntilWallClockMs = Long.MAX_VALUE,
                        confirmationState = GuardianApprovalConfirmationState.UNCONFIRMED,
                        evaluation = null,
                        denyingRuleNames = emptyMap()
                    )
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    private fun isCurrentGuardianApproval(
        request: GuardianApprovalEvaluationRequest,
        accepted: AcceptedRuleRuntimeSnapshot
    ): Boolean = synchronized(stateLock) {
        accepting.get() &&
            request.lifecycleGeneration == currentLifecycleGeneration &&
            accepted.runtimeRevision == currentAcceptedRuntime.runtimeRevision
    }

    /**
     * Preserves the approved R5 fallback when the evaluator cannot produce a normal result.
     * Eligibility is derived without session evidence, so this path cannot renew evidence or
     * make an unavailable evaluator look like an allow.
     */
    private fun failClosedEvaluation(
        snapshot: AppRuleSnapshot,
        packageName: String,
        useDayId: String,
        nowMs: Long,
        calculator: ConfigurableUseDayCalculator,
        useDayGenerationStartedAtMs: Long,
        availablePackages: Set<String>,
        essentialPackages: Set<String>,
        overrides: AppRuleOverrideState
    ): AppRulesEvaluation {
        val eligibility = AppRuleEvaluator.evaluate(
            snapshot = snapshot,
            packageName = packageName,
            useDayId = useDayId,
            sessions = emptyList(),
            nowMs = nowMs,
            zone = calculator.zone,
            useDayCalculator = calculator,
            useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
            availablePackages = availablePackages,
            essentialExcludedPackages = essentialPackages,
            overrides = overrides
        )
        val applicable = eligibility.evaluations
            .filter { it.isApplicable && it.isActive && !it.isSkipped }
        if (applicable.isEmpty()) return eligibility
        val denials = applicable.map { evaluation ->
            evaluation.copy(
                remainingMillis = 0L,
                isAllowed = false
            )
        }
        return AppRulesEvaluation(
            isAllowed = false,
            denyingRules = denials,
            evaluations = denials
        )
    }

    /**
     * Evaluator cancellation belongs to one request child. Cancellation of the worker itself
     * still reaches the serialized owner and terminates this generation.
     */
    private suspend fun evaluateRequestSafely(
        snapshot: AppRuleSnapshot,
        packageName: String,
        useDayId: String,
        nowMs: Long,
        calculator: ConfigurableUseDayCalculator,
        useDayGenerationStartedAtMs: Long,
        availablePackages: Set<String>,
        essentialExcludedPackages: Set<String>,
        overrides: AppRuleOverrideState
    ): SafeAppRuleEvaluationResult? {
        val workerContext = currentCoroutineContext()
        val owningWorkerJob = workerContext[Job]
        val requestJob = SupervisorJob(owningWorkerJob)
        val requestScope = CoroutineScope(workerContext + requestJob)
        return try {
            val result = requestScope.async {
                enforcement.checkSafely(
                    snapshot = snapshot,
                    packageName = packageName,
                    useDayId = useDayId,
                    nowMs = nowMs,
                    calculator = calculator,
                    useDayGenerationStartedAtMs = useDayGenerationStartedAtMs,
                    availablePackages = availablePackages,
                    essentialExcludedPackages = essentialExcludedPackages,
                    overrides = overrides,
                    onNonFatalError = ::reportNonFatal
                )
            }.await()
            if (result is SafeAppRuleEvaluationResult.Success && snapshot.isValid) {
                SafeAppRuleEvaluationResult.Success(applyRestCycles(snapshot, result.evaluation))
            } else result
        } catch (error: CancellationException) {
            if (owningWorkerJob?.isActive != true) throw error
            try {
                onRequestCancellation?.invoke(error)
            } catch (observerCancellation: CancellationException) {
                throw observerCancellation
            } catch (observerError: Throwable) {
                reportNonFatal(observerError)
            }
            null
        } finally {
            requestJob.cancel()
        }
    }

    private fun observeRest(
        accepted: AcceptedRuleRuntimeSnapshot,
        facts: ForegroundFacts,
        evidence: ForegroundEvidenceResult,
        guardianShowing: Boolean
    ) {
        val runtime = accepted.runtime
        val configs = runtime.snapshot.appRules.filter { it.isActive && it.restConfig != null }
            .associate { it.id to requireNotNull(it.restConfig) }
        val observedPackage = if (guardianShowing) "" else when (facts.displayState) {
            DisplayState.SCREEN_OFF, DisplayState.KEYGUARD -> ""
            DisplayState.UNKNOWN -> null
            DisplayState.UNLOCKED -> facts.activeRoot.packageName ?: evidence.outcomes
                .filterIsInstance<ForegroundEvidenceOutcome.Visible>()
                .firstOrNull { it.sessionEffect == SessionEvidenceEffect.RENEW }?.packageName
        }
        val useDayId = ConfigurableUseDayCalculator(resetTime = runtime.resetTime).idAt(facts.capturedAtWallMs)
        val suspended = mutableSetOf<String>()
        val modes = runtime.snapshot.appRules.filter { it.id in configs }.associate { rule ->
            val using = observedPackage?.let { packageName ->
                packageName.isNotEmpty() && packageName in rule.effectiveScope().resolve(
                    runtime.snapshot.appGroups, runtime.launchablePackages,
                    runtime.evidencePolicy.essentialPackages,
                    atMs = facts.capturedAtWallMs,
                    foregroundPackageFallback = packageName
                )
            }
            val skipped = using == true && AppRuleGuardianOverrides.isSkipped(
                runtime.overrideState, rule.id, useDayId, facts.capturedAtWallMs,
                runtime.useDayGenerationStartedAtMs
            )
            if (skipped) suspended.add(rule.id)
            rule.id to if (skipped) null else using
        }
        recordRest(configs, modes, facts.capturedAtElapsedMs, facts.capturedAtWallMs, suspended)
    }

    private fun observeGuardianRest(accepted: AcceptedRuleRuntimeSnapshot, atElapsedMs: Long, atWallMs: Long) {
        val configs = accepted.runtime.snapshot.appRules.filter { it.isActive && it.restConfig != null }
            .associate { it.id to requireNotNull(it.restConfig) }
        recordRest(configs, configs.keys.associateWith { false }, atElapsedMs, atWallMs)
    }

    private fun publishRestBoundary(
        accepted: AcceptedRuleRuntimeSnapshot,
        generation: LifecycleGeneration,
        nowWallMs: Long
    ) {
        val delay = restCycles.nextDelayMillis()
        if (delay == null && !restBoundaryPublished) return
        restBoundaryPublished = delay != null
        val due = delay?.let { if (nowWallMs > Long.MAX_VALUE - it) Long.MAX_VALUE else nowWallMs + it }
        outcomeSink.publish(DecisionOutcome.RestBoundaryReady(generation, accepted.runtimeRevision, due))
    }

    private fun applyRestCycles(snapshot: AppRuleSnapshot, evaluation: AppRulesEvaluation): AppRulesEvaluation {
        val configs = snapshot.appRules.associate { it.id to it.restConfig }
        val results = evaluation.evaluations.map { result ->
            val config = configs[result.ruleId] ?: return@map result
            val allowance = config.usageLimitMinutes.coerceAtMost(Long.MAX_VALUE / 60_000L) * 60_000L
            val used = restCycles.usedMillis(result.ruleId)
            val remaining = (allowance - used).coerceAtLeast(0L)
            result.copy(
                usedMillis = used, allowanceMillis = allowance, remainingMillis = remaining,
                isAllowed = !result.isActive || result.isSkipped || remaining > 0L,
                directAllowanceMillis = allowance, guardianAllowanceMillis = 0L,
                guardianUsedMillis = 0L, guardianRemainingMillis = 0L,
                isAllowanceExhausted = result.isActive && !result.isSkipped && remaining == 0L
            )
        }
        return AppRulesEvaluation(results.all { it.isAllowed }, results.filterNot { it.isAllowed }, results)
    }

    private suspend fun publishRecheckPlan(
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot,
        packageName: String,
        evaluation: AppRulesEvaluation,
        useDayId: String,
        calculator: ConfigurableUseDayCalculator
    ) {
        val semanticPlan = AppRuleRecheckPlanner.nextPlan(
            snapshot = accepted.runtime.snapshot,
            evaluation = evaluation,
            overrideState = accepted.runtime.overrideState,
            useDayId = useDayId,
            nowMs = request.observation.capturedAtWallMs,
            useDayGenerationStartedAtMs = accepted.runtime.useDayGenerationStartedAtMs,
            zone = calculator.zone,
            useDayCalculator = calculator
        )
        val plan = semanticPlan?.copy(
            delayMillis = AppRuleWallClockScheduler.delayUntil(
                dueAtWallClockMs = semanticPlan.dueAtWallClockMs,
                nowWallClockMs = request.observation.capturedAtWallMs,
                nowElapsedRealtimeMs = request.observation.capturedAtElapsedMs
            )
        )
        var expectedRegistrationSourceOrderIdentity: SourceOrderIdentity? = null
        synchronized(stateLock) {
            if (!accepting.get() ||
                request.lifecycleGeneration != currentLifecycleGeneration ||
                accepted.runtimeRevision != currentAcceptedRuntime.runtimeRevision
            ) return
            if (plan == null) {
                wallClockBoundaries.remove(packageName)
                expectedRegistrationSourceOrderIdentity =
                    boundarySourceOrderIdentities.remove(packageName)
            } else {
                wallClockBoundaries[packageName] = plan.dueAtWallClockMs
                boundarySourceOrderIdentities[packageName] = request.sourceOrderIdentity
            }
        }
        if (!isCurrent(request, accepted)) return
        try {
            runInterruptible {
                outcomeSink.publish(
                    DecisionOutcome.RecheckPlanReady(
                        RecheckPlanUpdate(
                            sourceOrderIdentity = request.sourceOrderIdentity,
                            lifecycleGeneration = request.lifecycleGeneration,
                            acceptedRuntimeRevision = accepted.runtimeRevision,
                            packageName = packageName,
                            plan = plan,
                            expectedRegistrationSourceOrderIdentity =
                                expectedRegistrationSourceOrderIdentity
                        )
                    )
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    private suspend fun publishRecheckCancellation(
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot,
        packageName: String
    ) {
        val expectedRegistrationSourceOrderIdentity = synchronized(stateLock) {
            if (!accepting.get() ||
                request.lifecycleGeneration != currentLifecycleGeneration ||
                accepted.runtimeRevision != currentAcceptedRuntime.runtimeRevision
            ) return
            wallClockBoundaries.remove(packageName)
            boundarySourceOrderIdentities.remove(packageName)
        }
        if (!isCurrent(request, accepted)) return
        try {
            runInterruptible {
                outcomeSink.publish(
                    DecisionOutcome.RecheckPlanReady(
                        RecheckPlanUpdate(
                            sourceOrderIdentity = request.sourceOrderIdentity,
                            lifecycleGeneration = request.lifecycleGeneration,
                            acceptedRuntimeRevision = accepted.runtimeRevision,
                            packageName = packageName,
                            plan = null,
                            expectedRegistrationSourceOrderIdentity =
                                expectedRegistrationSourceOrderIdentity
                        )
                    )
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    private suspend fun processUsageReset(work: Work.UsageReset) {
        val restarts = sessionPersistence.usageResetRestarts(work.request)
        try {
            sessionPersistence.closeSessionsLeftOpen(
                work.request.resetAtMs,
                currentAcceptedRuntime.runtime
            )
            sessionPersistence.endLeftSessionsForReset(work.request)
            val result = usageResetRepository.resetAndStartSessions(
                request = work.request,
                restarts = restarts
            )
            sessionPersistence.applyUsageReset(
                request = work.request,
                result = result,
                resetAtElapsedMs = work.resetAtElapsedMs,
                restarts = restarts
            )
            sessionPersistence.forgetLeftSessions(work.request)
            publishUsageResetComplete(work.request, succeeded = true)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
            publishUsageResetComplete(work.request, succeeded = false)
        } finally {
            synchronized(stateLock) {
                pendingUsageResetPackages.removeAll(work.request.packageNames)
            }
        }
    }

    private suspend fun publishUsageResetComplete(
        request: UsageResetRequest,
        succeeded: Boolean
    ) {
        try {
            runInterruptible {
                outcomeSink.publish(
                    DecisionOutcome.UsageResetFinished(request, succeeded)
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    private suspend fun processSettlement(work: Work.Settlement) {
        try {
            val runtime = currentAcceptedRuntime.runtime
            val openSessionsMoved =
                moveOpenSessionsToCurrentUseDay(work.request.wallClockMs, runtime)
            val result = coordinator?.reconcileSettlement(work.request.wallClockMs)
            val succeeded = result?.committed == true
            if (openSessionsMoved && succeeded) deleteSettledRecords(result?.useDay, runtime)
            publishSettlementComplete(work.request, succeeded, result)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
            publishSettlementComplete(work.request, succeeded = false, result = null)
        }
    }

    /**
     * This worker fails every later decision once a row it still writes is deleted. Open sessions
     * therefore move to the current use day before anything older is removed.
     */
    private suspend fun moveOpenSessionsToCurrentUseDay(
        nowWallMs: Long,
        runtime: RuleRuntimeSnapshot
    ): Boolean = try {
        sessionPersistence.reconcileOpenSessions(nowWallMs, elapsedRealtimeMs(), runtime)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        reportNonFatal(error)
        false
    }

    private suspend fun deleteSettledRecords(
        useDay: SettlementUseDay?,
        runtime: RuleRuntimeSnapshot
    ) {
        // A different generation means the reset time changed and the open sessions still follow
        // the old one. The next settlement deletes.
        if (useDay == null || useDay.generationStartedAtMs != runtime.useDayGenerationStartedAtMs) {
            return
        }
        try {
            repository.cleanupBeforeUseDay(useDay.id, useDay.generationStartedAtMs)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // The settlement is already stored, so a failed delete must not report it as failed.
            reportNonFatal(error)
        }
    }

    private suspend fun publishSettlementComplete(
        request: SettlementRequest,
        succeeded: Boolean,
        result: RolloverCoordinatorResult?
    ) {
        try {
            runInterruptible {
                outcomeSink.publish(
                    DecisionOutcome.SettlementFinished(request, succeeded, result)
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }


    private fun acceptRuntimePublication(request: DecisionRequest): AcceptedRuleRuntimeSnapshot? =
        synchronized(stateLock) {
            if (!accepting.get() || request.lifecycleGeneration != currentLifecycleGeneration) {
                return null
            }
            val publication = request.runtimePublication
            if (publication != null) {
                if (publication.runtimeRevision.value <= currentAcceptedRuntime.runtimeRevision.value) {
                    return null
                }
                currentAcceptedRuntime = AcceptedRuleRuntimeSnapshot(
                    runtime = publication.candidateRuntime,
                    runtimeRevision = publication.runtimeRevision
                )
            }
            currentAcceptedRuntime
        }

    private fun isCurrent(
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot
    ): Boolean = synchronized(stateLock) {
        accepting.get() &&
            request.lifecycleGeneration == currentLifecycleGeneration &&
            accepted.runtimeRevision == currentAcceptedRuntime.runtimeRevision
    }

    private fun publish(
        request: DecisionRequest,
        accepted: AcceptedRuleRuntimeSnapshot,
        packageDecisions: List<PackageDecision>,
        commitStatus: CommitStatus,
        followUp: FollowUpKind,
        publicationStatus: PublicationStatus,
        windowView: ForegroundWindowView = ForegroundWindowView.UNOBSERVED
    ) {
        if (!isCurrent(request, accepted)) return
        try {
            outcomeSink.publish(
                DecisionOutcome.EnforcementOutcome(
                    sourceOrderIdentity = request.sourceOrderIdentity,
                    lifecycleGeneration = request.lifecycleGeneration,
                    acceptedRuntimeRevision = accepted.runtimeRevision,
                    packageDecisions = packageDecisions,
                    commitStatus = commitStatus,
                    followUp = followUp,
                    publicationStatus = publicationStatus,
                    windowView = windowView
                )
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            reportNonFatal(error)
        }
    }

    private fun reportNonFatal(error: Throwable) {
        try {
            onNonFatalError(error)
        } catch (_: Throwable) {
            // A logging failure must not terminate the serialized owner.
        }
    }
}

/** Private worker-owned session persistence. */
private class SerializedForegroundSessionPersistence(
    private val repository: CurrentUseDaySessionRepository,
    private var mayHaveSessionsLeftOpen: Boolean
) {
    private data class ActiveSession(
        val packageName: String,
        val useDayId: String,
        val useDayGenerationStartedAtMs: Long,
        val sessionId: Long,
        val recordingEnabled: Boolean,
        val statisticsTracked: Boolean,
        var lastCommittedWallMs: Long,
        var lastCommittedElapsedMs: Long,
        /** When the app stopped being shown. Set until the save that ends the session succeeds. */
        var leftAtWallMs: Long? = null
    )

    private val active = LinkedHashMap<String, ActiveSession>()

    suspend fun reconcile(
        visiblePackages: Set<String>,
        nowWallMs: Long,
        nowElapsedMs: Long,
        runtime: RuleRuntimeSnapshot
    ): Boolean {
        val calculator = ConfigurableUseDayCalculator(resetTime = runtime.resetTime)
        val currentUseDayId = calculator.idAt(nowWallMs)
        val usageTrackingDecision = runtime.usageTrackingDecision
        val recordingEnabled = usageTrackingDecision.shouldRecordSessions
        // Stamped before any save: a save that fails is retried on a later event, which must not
        // count the time in between.
        active.values.forEach { session ->
            if (session.packageName !in visiblePackages && session.leftAtWallMs == null) {
                session.leftAtWallMs = nowWallMs
            }
        }
        // A failure here fails this event, and the next one tries again.
        closeSessionsLeftOpen(currentUseDayId)
        val existingPackages = active.keys.toList()
        val suppressLaunchForRotation = mutableSetOf<String>()
        for (packageName in existingPackages) {
            val session = active[packageName] ?: continue
            val sessionBoundaryChanged =
                session.useDayGenerationStartedAtMs != runtime.useDayGenerationStartedAtMs ||
                    session.recordingEnabled != recordingEnabled ||
                    session.statisticsTracked != usageTrackingDecision.recordStatistics
            val remainsVisible = session.leftAtWallMs == null &&
                session.useDayId == currentUseDayId &&
                !sessionBoundaryChanged
            if (remainsVisible) {
                if (!flush(session, nowWallMs, nowElapsedMs)) return false
            } else {
                // Still shown and never left: only the record is split, so this is not a launch.
                if (session.leftAtWallMs == null) suppressLaunchForRotation += packageName
                if (!close(session, nowWallMs, nowElapsedMs)) return false
            }
        }
        visiblePackages.forEach { packageName ->
            if (packageName in active || !recordingEnabled) return@forEach
            val id = repository.startSessionAtGeneration(
                useDayId = currentUseDayId,
                packageName = packageName,
                startedAtMs = nowWallMs,
                generationStartedAtMs = runtime.useDayGenerationStartedAtMs,
                statisticsTracked = usageTrackingDecision.recordStatistics
            )
            // Registered before the launch is recorded: a row this worker forgets stays open.
            active[packageName] = ActiveSession(
                packageName = packageName,
                useDayId = currentUseDayId,
                useDayGenerationStartedAtMs = runtime.useDayGenerationStartedAtMs,
                sessionId = id,
                recordingEnabled = recordingEnabled,
                statisticsTracked = usageTrackingDecision.recordStatistics,
                lastCommittedWallMs = nowWallMs,
                lastCommittedElapsedMs = nowElapsedMs
            )
            if (usageTrackingDecision.recordStatistics &&
                packageName !in suppressLaunchForRotation
            ) {
                repository.recordLaunch(
                    useDayId = currentUseDayId,
                    packageName = packageName,
                    launchedAtMs = nowWallMs,
                    generationStartedAtMs = runtime.useDayGenerationStartedAtMs
                )
                repository.recordLaunchStatistics(packageName, nowWallMs)
            }
        }
        return true
    }

    /**
     * An open row counts as used until now, and nothing else will end the ones an earlier worker
     * left. Work that does not [reconcile] calls this before it reads or changes the rows.
     */
    suspend fun closeSessionsLeftOpen(nowWallMs: Long, runtime: RuleRuntimeSnapshot) =
        closeSessionsLeftOpen(ConfigurableUseDayCalculator(resetTime = runtime.resetTime).idAt(nowWallMs))

    private suspend fun closeSessionsLeftOpen(currentUseDayId: String) {
        if (!mayHaveSessionsLeftOpen) return
        repository.recoverOpenSessionsThrough(currentUseDayId)
        mayHaveSessionsLeftOpen = false
    }

    /** Every package with an open session, including one whose ending save has not succeeded. */
    fun trackedPackages(): Set<String> = active.keys.toSet()

    /** The packages with an open session that have not left. */
    fun shownPackages(): Set<String> = active.values
        .filter { it.leftAtWallMs == null }
        .mapTo(LinkedHashSet()) { it.packageName }

    suspend fun reconcileOpenSessions(
        nowWallMs: Long,
        nowElapsedMs: Long,
        runtime: RuleRuntimeSnapshot
    ): Boolean = reconcile(
        visiblePackages = shownPackages(),
        nowWallMs = nowWallMs,
        nowElapsedMs = nowElapsedMs,
        runtime = runtime
    )

    fun usageResetRestarts(request: UsageResetRequest): List<UsageResetSessionRestart> =
        active.values
            // An app that left is not on screen, so it gets no new row and no launch.
            .filter { it.packageName in request.packageNames && it.leftAtWallMs == null }
            .map { session ->
                UsageResetSessionRestart(
                    useDayId = request.useDayId,
                    packageName = session.packageName,
                    startedAtMs = request.resetAtMs,
                    generationStartedAtMs = request.generationStartedAtMs,
                    activeSessionId = session.sessionId,
                    persistedThroughMs = session.lastCommittedWallMs.coerceAtMost(
                        request.resetAtMs
                    ),
                    statisticsTracked = session.statisticsTracked,
                    recordLaunch = true
                )
            }

    /**
     * The reset deletes these rows, and saving to a deleted row fails for good. An open row would
     * be subtracted from the daily totals as if it ran until the reset, so each one first ends at
     * what is already saved.
     */
    suspend fun endLeftSessionsForReset(request: UsageResetRequest) {
        leftSessionsIn(request).forEach {
            repository.updateSessionEnd(it.sessionId, it.lastCommittedWallMs)
        }
    }

    fun forgetLeftSessions(request: UsageResetRequest) {
        leftSessionsIn(request).forEach { active.remove(it.packageName) }
    }

    /** Sessions whose app left, without a successful save, among the rows the reset removes. */
    private fun leftSessionsIn(request: UsageResetRequest): List<ActiveSession> =
        active.values.filter {
            it.leftAtWallMs != null &&
                it.packageName in request.packageNames &&
                it.useDayId == request.useDayId &&
                it.useDayGenerationStartedAtMs >= request.generationStartedAtMs
        }

    fun applyUsageReset(
        request: UsageResetRequest,
        result: UsageResetResult,
        resetAtElapsedMs: Long,
        restarts: List<UsageResetSessionRestart>
    ) {
        restarts.forEach { restart ->
            val restartedSessionId = checkNotNull(
                result.restartedSessionIds[restart.packageName]
            ) {
                "usage reset did not return a replacement session for ${restart.packageName}"
            }
            check(restartedSessionId != 0L) {
                "usage reset returned an invalid replacement session for ${restart.packageName}"
            }
            val session = active[restart.packageName] ?: return@forEach
            active[restart.packageName] = session.copy(
                useDayId = request.useDayId,
                useDayGenerationStartedAtMs = request.generationStartedAtMs,
                sessionId = restartedSessionId,
                lastCommittedWallMs = request.resetAtMs,
                lastCommittedElapsedMs = maxOf(
                    resetAtElapsedMs,
                    session.lastCommittedElapsedMs
                )
            )
        }
    }

    fun clear() {
        active.clear()
    }

    private suspend fun close(
        session: ActiveSession,
        nowWallMs: Long,
        nowElapsedMs: Long
    ): Boolean {
        if (!flush(session, nowWallMs, nowElapsedMs)) return false
        repository.finishSession(session.sessionId, session.leftAtWallMs ?: nowWallMs)
        active.remove(session.packageName)
        return true
    }

    private suspend fun flush(
        session: ActiveSession,
        nowWallMs: Long,
        nowElapsedMs: Long
    ): Boolean {
        val endWallMs = maxOf(session.leftAtWallMs ?: nowWallMs, session.lastCommittedWallMs)
        if (session.sessionId == 0L) return false
        if (endWallMs > session.lastCommittedWallMs) {
            val usage = if (session.statisticsTracked) {
                splitIntoHourlyCheckpoints(
                    packageName = session.packageName,
                    startWallMs = session.lastCommittedWallMs,
                    endWallMs = endWallMs
                )
            } else {
                emptyList()
            }
            if (!repository.commitSessionCheckpoint(session.sessionId, endWallMs, usage)) {
                return false
            }
        }
        session.lastCommittedWallMs = endWallMs
        session.lastCommittedElapsedMs = maxOf(nowElapsedMs, session.lastCommittedElapsedMs)
        return true
    }

    private fun splitIntoHourlyCheckpoints(
        packageName: String,
        startWallMs: Long,
        endWallMs: Long
    ): List<ForegroundUsageCheckpoint> {
        if (endWallMs <= startWallMs) return emptyList()
        val zone = ZoneId.systemDefault()
        val checkpoints = ArrayList<ForegroundUsageCheckpoint>()
        var cursor = startWallMs
        while (cursor < endWallMs) {
            val local = Instant.ofEpochMilli(cursor).atZone(zone)
            val nextHour = local
                .plusHours(1)
                .withMinute(0)
                .withSecond(0)
                .withNano(0)
                .toInstant()
                .toEpochMilli()
            val segmentEnd = minOf(endWallMs, nextHour)
            checkpoints += ForegroundUsageCheckpoint(
                date = TimeTools.dayKey(local.toLocalDate()),
                packageName = packageName,
                hour = local.hour,
                durationMs = segmentEnd - cursor,
                lastUsedMs = segmentEnd
            )
            cursor = segmentEnd
        }
        return checkpoints
    }
}
