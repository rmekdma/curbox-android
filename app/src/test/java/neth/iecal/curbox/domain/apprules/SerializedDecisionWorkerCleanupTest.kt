package neth.iecal.curbox.domain.apprules

import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** 정산 뒤 worker가 지난 사용 기록을 지우는 조건. 열려 있는 앱의 기록은 계속 이어져야 한다. */
class SerializedDecisionWorkerCleanupTest {

    private val zone = ZoneId.systemDefault()
    private val repository = RoomLikeSessionRepository()
    private val outcomes = ConcurrentLinkedQueue<DecisionOutcome>()
    private val errors = ConcurrentLinkedQueue<String>()
    private var workers = ArrayList<SerializedDecisionWorker>()

    private var settings = settings(resetHour = 4, generation = 0L)
    private var acceptCommit = true
    private var yesterdayRowsAtCommit = -1
    private var sourceOrder = 0L

    @After
    fun stopWorkers() {
        workers.forEach {
            it.stop(RecoveryOnlyStop(0L, StopReason.DESTROY, LifecycleGeneration(1L)))
        }
    }

    @Test
    fun theOpenAppKeepsRecordingAcrossTheBoundarySettlementAndCleanup() {
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))

        settle(worker, at(18, 4, 10))

        assertEquals("the settlement saw yesterday's records", 1, yesterdayRowsAtCommit)
        assertEquals("yesterday's records are deleted", 0, rowsOf(YESTERDAY).size)
        assertEquals(listOf(OPEN), rowsOf(TODAY).map { it.packageName })
        assertEquals("the move to the new use day is not a launch", listOf(OPEN), repository.launches.toList())
        // 10분 보관에 어제 지급 30분 중 경계까지 쓴 10분을 뺀 20분을 더한다.
        assertEquals(30L, settings.appRuleRolloverState.pools.getValue(ROLLOVER_RULE).accumulatedMinutes)

        observe(worker, OPEN, at(18, 4, 11))
        observe(worker, BLOCKED, at(18, 4, 12))

        assertEquals(emptyList<String>(), errors.toList())
        assertEquals(listOf(OPEN, OPEN, BLOCKED), decidedPackages())
        assertEquals(at(18, 4, 12), rowsOf(TODAY).single { it.packageName == OPEN }.endedAtMs)
    }

    /** 통계만 켜고 앱 규칙이 없으면 저장할 보관함이 없다. 그래도 어제 기록은 쌓이지 않아야 한다. */
    @Test
    fun withoutAppRulesYesterdayIsStillDeleted() {
        settings = Settings(useDayResetHour = 4, useDayResetMinute = 0)
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))
        assertEquals("yesterday was recorded", 1, rowsOf(YESTERDAY).size)

        settle(worker, at(18, 4, 10))

        assertEquals(0, rowsOf(YESTERDAY).size)
        assertEquals(listOf(OPEN), rowsOf(TODAY).map { it.packageName })
    }

    @Test
    fun aRejectedCommitKeepsYesterdayUntilALaterSettlementIsStored() {
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))

        acceptCommit = false
        settle(worker, at(18, 4, 10))
        assertEquals(1, rowsOf(YESTERDAY).size)

        acceptCommit = true
        settle(worker, at(18, 4, 20))
        assertEquals(0, rowsOf(YESTERDAY).size)
    }

    @Test
    fun aFailedDeleteKeepsTheSettlementAndTheNextSettlementFinishesIt() {
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))

        repository.failCleanup = true
        settle(worker, at(18, 4, 10))
        assertEquals(listOf(true), settlementResults())
        assertEquals(listOf("cleanup failed"), errors.toList())
        assertEquals(1, rowsOf(YESTERDAY).size)

        repository.failCleanup = false
        settle(worker, at(18, 4, 20))
        assertEquals(0, rowsOf(YESTERDAY).size)
    }

    @Test
    fun aFailedSaveOfTheOpenAppStillSettlesButDeletesNothing() {
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))

        repository.failCheckpoint = true
        settle(worker, at(18, 4, 10))

        assertEquals(listOf(true), settlementResults())
        assertEquals(listOf("checkpoint failed"), errors.toList())
        assertEquals(1, rowsOf(YESTERDAY).size)
    }

    @Test
    fun aResetTimeChangeTheWorkerHasNotReceivedYetDeletesNothing() {
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))
        settings = settings(resetHour = 6, generation = at(18, 3, 55))

        settle(worker, at(18, 4, 10))

        assertEquals(1, rowsOf(YESTERDAY).size)
    }

    @Test
    fun aLaterResetTimeDeletesAtTheNewTimeAndNotAtTheOldOne() {
        // 하루 시작을 04:00에서 06:00으로 늦췄다. 04:10의 정산에서 8월 17일은 아직 오늘이다.
        settings = settings(resetHour = 6, generation = at(17, 12, 0))
        val worker = worker()
        observe(worker, OPEN, at(18, 3, 50))

        settle(worker, at(18, 4, 10))
        observe(worker, OPEN, at(18, 4, 11))

        assertEquals(emptyList<String>(), errors.toList())
        assertEquals(listOf(OPEN, OPEN), decidedPackages())
        assertEquals(at(18, 4, 11), rowsOf(YESTERDAY).single().endedAtMs)

        settle(worker, at(18, 6, 10))
        observe(worker, BLOCKED, at(18, 6, 11))

        assertEquals(emptyList<String>(), errors.toList())
        assertEquals(0, rowsOf(YESTERDAY).size)
        assertEquals(listOf(OPEN, OPEN, BLOCKED), decidedPackages())
    }

    private fun at(day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(2026, 8, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun rowsOf(useDayId: String) = repository.rows.values.filter { it.useDayId == useDayId }

    private fun decidedPackages() = outcomes
        .filterIsInstance<DecisionOutcome.EnforcementOutcome>()
        .flatMap { outcome -> outcome.packageDecisions.map { it.packageName } }

    private fun settlementResults() = outcomes
        .filterIsInstance<DecisionOutcome.SettlementFinished>()
        .map { it.succeeded }

    /** 두 앱 모두 0분 규칙이 있고, OPEN의 규칙에는 어제 지급 30분과 보관 10분이 있다. */
    private fun settings(resetHour: Int, generation: Long) = Settings(
        appRuleSnapshot = AppRuleSnapshot(
            listOf(
                AppRuleAppGroup("open-group", "Open", listOf(OPEN)),
                AppRuleAppGroup("blocked-group", "Blocked", listOf(BLOCKED))
            ),
            listOf(
                AppRule(
                    id = ROLLOVER_RULE,
                    appGroupId = "open-group",
                    allowedMinutes = 0L,
                    rolloverEnabled = true,
                    guardianExtraTimeAllowed = true
                ),
                AppRule(id = "blocked-rule", appGroupId = "blocked-group", allowedMinutes = 0L)
            )
        ),
        appRuleRolloverState = AppRuleRolloverState(
            pools = mapOf(ROLLOVER_RULE to RuleRolloverPool(ROLLOVER_RULE, 10L, YESTERDAY))
        ),
        appRuleOverrideState = AppRuleOverrideState(
            useDayId = YESTERDAY,
            useDayGenerationStartedAtMs = generation,
            grants = listOf(
                AppRuleGuardianGrant(ROLLOVER_RULE, YESTERDAY, at(17, 13, 0), 30 * 60_000L)
            )
        ),
        useDayResetHour = resetHour,
        useDayResetMinute = 0,
        useDayGenerationStartedAtMs = generation
    )

    /** A worker that accepted the current [settings], as the service publishes them. */
    private fun worker(): SerializedDecisionWorker {
        val accepted = settings
        return SerializedDecisionWorker(
            lifecycleGeneration = LifecycleGeneration(1L),
            firstWorkerOfConnection = false,
            acceptedRuntime = AcceptedRuleRuntimeSnapshot(
                RuleRuntimeSnapshot(
                    snapshot = accepted.appRuleSnapshot,
                    resetTime = UseDayResetTime(accepted.useDayResetHour, accepted.useDayResetMinute),
                    useDayGenerationStartedAtMs = accepted.useDayGenerationStartedAtMs,
                    launchablePackages = setOf(OPEN, BLOCKED)
                ),
                RuntimeRevision(1L)
            ),
            repository = repository,
            outcomeSink = object : DecisionOutcomeSink {
                override fun publish(outcome: DecisionOutcome) {
                    outcomes += outcome
                }
            },
            usageResetRepository = object : UsageResetRepository {
                override suspend fun reset(request: UsageResetRequest): UsageResetResult =
                    error("not used")
            },
            onNonFatalError = { errors += it.message.orEmpty() },
            coordinator = AppRuleRolloverCoordinator(
                sessionRepository = repository,
                zone = { zone },
                readSettings = { settings },
                writeRolloverState = { state, _ ->
                    yesterdayRowsAtCommit = rowsOf(YESTERDAY).size
                    if (acceptCommit) settings = settings.copy(appRuleRolloverState = state)
                    acceptCommit
                }
            )
        ).also { workers.add(it) }
    }

    private fun observe(worker: SerializedDecisionWorker, packageName: String, atMs: Long) {
        sourceOrder += 1
        val accepted = worker.submit(
            DecisionRequest(
                sourceOrderIdentity = SourceOrderIdentity(sourceOrder),
                lifecycleGeneration = LifecycleGeneration(1L),
                reason = ObservationKind.REAL_EVENT,
                observation = ForegroundFacts(
                    capturedAtWallMs = atMs,
                    capturedAtElapsedMs = atMs,
                    signal = SignalFact(
                        kind = ObservationKind.REAL_EVENT,
                        eventPackage = packageName,
                        eventWallMs = atMs,
                        eventElapsedMs = atMs
                    ),
                    activeRoot = ActiveRootFact(
                        packageName = packageName,
                        readState = ForegroundReadState.AVAILABLE
                    ),
                    applicationWindows = ApplicationWindowsFact(
                        packages = setOf(packageName),
                        readState = ForegroundReadState.AVAILABLE
                    ),
                    displayState = DisplayState.UNLOCKED
                )
            )
        )
        check(accepted == SubmissionResult.ACCEPTED) { "setup: $packageName was $accepted" }
        awaitIdle(worker)
    }

    private fun settle(worker: SerializedDecisionWorker, atMs: Long) {
        val accepted = worker.submitSettlement(SettlementRequest(atMs))
        check(accepted == SubmissionResult.ACCEPTED) { "setup: settlement was $accepted" }
        awaitIdle(worker)
    }

    private fun awaitIdle(worker: SerializedDecisionWorker) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (worker.drainSnapshot().hasWork && System.nanoTime() < deadline) Thread.yield()
        check(!worker.drainSnapshot().hasWork) { "setup: the worker did not finish" }
    }

    /**
     * Fails where the Room repository fails (a checkpoint for a row that no longer exists) and
     * deletes the rows that ForegroundSessionDao.deleteBeforeUseDayGeneration deletes.
     */
    private class RoomLikeSessionRepository : CurrentUseDaySessionRepository {
        val rows = ConcurrentHashMap<Long, ForegroundSession>()
        val launches = ConcurrentLinkedQueue<String>()
        var failCheckpoint = false
        var failCleanup = false
        private val nextId = AtomicLong(1L)

        override suspend fun startSession(
            useDayId: String,
            packageName: String,
            startedAtMs: Long
        ): Long = startSessionAtGeneration(useDayId, packageName, startedAtMs, 0L, true)

        override suspend fun startSessionAtGeneration(
            useDayId: String,
            packageName: String,
            startedAtMs: Long,
            generationStartedAtMs: Long,
            statisticsTracked: Boolean
        ): Long {
            val id = nextId.getAndIncrement()
            rows[id] = ForegroundSession(
                id, useDayId, packageName, startedAtMs, null, generationStartedAtMs
            )
            return id
        }

        override suspend fun recordLaunch(
            useDayId: String,
            packageName: String,
            launchedAtMs: Long,
            generationStartedAtMs: Long
        ) {
            launches += packageName
        }

        override suspend fun finishSession(id: Long, endedAtMs: Long) {
            rows.computeIfPresent(id) { _, row ->
                if (row.endedAtMs == null) row.copy(endedAtMs = endedAtMs) else row
            }
        }

        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) {
            rows.computeIfPresent(id) { _, row -> row.copy(endedAtMs = endedAtMs) }
        }

        override suspend fun commitSessionCheckpoint(
            id: Long,
            endedAtMs: Long,
            usage: List<ForegroundUsageCheckpoint>
        ): Boolean {
            check(!failCheckpoint) { "checkpoint failed" }
            val updated = rows.computeIfPresent(id) { _, row -> row.copy(endedAtMs = endedAtMs) }
            check(updated != null) { "foreground session checkpoint row disappeared: $id" }
            return true
        }

        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> =
            rows.values.filter { it.useDayId == useDayId }.sortedBy { it.id }

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> =
            sessionsForUseDay(useDayId).sinceGeneration(generationStartedAtMs)

        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) {
            sessionsForUseDay(useDayId).forEach { finishSession(it.id, endedAtMs) }
        }

        override suspend fun cleanupBeforeUseDay(
            currentUseDayId: String,
            generationStartedAtMs: Long
        ) {
            check(!failCleanup) { "cleanup failed" }
            rows.values.removeIf {
                it.useDayId < currentUseDayId ||
                    (it.useDayId == currentUseDayId && generationStartedAtMs > 0L &&
                        it.useDayGenerationStartedAtMs < generationStartedAtMs)
            }
        }
    }

    private companion object {
        const val OPEN = "com.example.open"
        const val BLOCKED = "com.example.blocked"
        const val ROLLOVER_RULE = "rollover-rule"
        const val YESTERDAY = "2026-08-17"
        const val TODAY = "2026-08-18"
    }
}
