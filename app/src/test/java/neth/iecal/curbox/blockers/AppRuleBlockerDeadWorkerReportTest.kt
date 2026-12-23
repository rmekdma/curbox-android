package neth.iecal.curbox.blockers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.domain.apprules.AcceptedRuleRuntimeSnapshot
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DecisionOutcomeSink
import neth.iecal.curbox.domain.apprules.LifecycleGeneration
import neth.iecal.curbox.domain.apprules.RecoveryOnlyStop
import neth.iecal.curbox.domain.apprules.RuleRuntimeSnapshot
import neth.iecal.curbox.domain.apprules.RuntimeRevision
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import neth.iecal.curbox.domain.apprules.StopReason
import neth.iecal.curbox.domain.apprules.UsageResetRepository
import neth.iecal.curbox.domain.apprules.UsageResetRequest
import neth.iecal.curbox.domain.apprules.UsageResetResult
import neth.iecal.curbox.domain.apprules.UsageResetSessionRestart
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A decision worker that ends on its own leaves one record. A requested stop leaves none. */
class AppRuleBlockerDeadWorkerReportTest {

    private val workerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val reports = mutableListOf<Throwable>()

    @After
    fun tearDown() = workerScope.cancel()

    private fun stopRequest(reason: StopReason) = RecoveryOnlyStop(
        requestedAtElapsedMs = 0L,
        reason = reason,
        lifecycleGeneration = LifecycleGeneration(1L)
    )

    private fun retire(worker: SerializedDecisionWorker): Boolean = retireIfNotReady(
        worker = worker,
        stopRequest = { stopRequest(StopReason.REPLACEMENT) },
        report = { reports += it }
    )

    @Test
    fun aWorkerThatEndedOnItsOwnIsReportedOnce() {
        val worker = worker()
        workerScope.cancel()

        assertTrue(retire(worker))
        // A second look at the same dead worker must not add a second record.
        assertTrue(retire(worker))

        assertEquals(1, reports.size)
    }

    @Test
    fun aRunningWorkerAndARequestedStopAreNotReported() {
        assertFalse("a running worker is kept", retire(worker()))
        listOf(StopReason.REPLACEMENT, StopReason.DESTROY).forEach { reason ->
            val stopped = worker().also { it.stop(stopRequest(reason)) }
            assertTrue(retire(stopped))
        }

        assertEquals(emptyList<Throwable>(), reports)
    }

    private fun worker() = SerializedDecisionWorker(
        lifecycleGeneration = LifecycleGeneration(1L),
        firstWorkerOfConnection = false,
        acceptedRuntime = AcceptedRuleRuntimeSnapshot(
            RuleRuntimeSnapshot(
                snapshot = AppRuleSnapshot(),
                resetTime = UseDayResetTime(),
                useDayGenerationStartedAtMs = 0L
            ),
            RuntimeRevision(1L)
        ),
        repository = UnusedSessions,
        outcomeSink = object : DecisionOutcomeSink {
            override fun publish(outcome: DecisionOutcome) = Unit
        },
        usageResetRepository = UnusedUsageReset,
        workerScope = workerScope
    )

    /** No work is submitted, so the worker never reads or writes. */
    private object UnusedSessions : CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long = error("unused")
        override suspend fun finishSession(id: Long, endedAtMs: Long) = error("unused")
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = error("unused")
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = error("unused")
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = error("unused")
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = error("unused")
    }

    private object UnusedUsageReset : UsageResetRepository {
        override suspend fun reset(request: UsageResetRequest): UsageResetResult = error("unused")
        override suspend fun resetAndStartSessions(
            request: UsageResetRequest,
            restarts: List<UsageResetSessionRestart>
        ): UsageResetResult = error("unused")
    }
}
