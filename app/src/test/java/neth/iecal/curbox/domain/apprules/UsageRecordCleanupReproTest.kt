package neth.iecal.curbox.domain.apprules

import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.GuardianExtraTimeGrantWrite
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.Assert.assertEquals
import org.junit.Test

/** 정산이나 규칙 판정에 아직 필요한 기록이 먼저 사라지는 경우의 재현. */
class UsageRecordCleanupReproTest {

    private val zone = ZoneId.systemDefault()

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(2026, 8, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun otherAppsStillGetDecisionsAfterTheOpenAppSessionRowIsDeleted() {
        // 하루 시작을 04:00에서 06:00으로 늦췄다. 04:30은 새 시각으로는 어제, 옛 시각으로는 오늘이다.
        val newResetTime = UseDayResetTime(hour = 6, minute = 0)
        val oldCalculator = ConfigurableUseDayCalculator(zone, UseDayResetTime(hour = 4, minute = 0))
        val repository = RoomLikeSessionRepository()
        val outcomes = ConcurrentLinkedQueue<DecisionOutcome.EnforcementOutcome>()
        val errors = ConcurrentLinkedQueue<Throwable>()
        val worker = SerializedDecisionWorker(
            lifecycleGeneration = LifecycleGeneration(1L),
            acceptedRuntime = AcceptedRuleRuntimeSnapshot(
                RuleRuntimeSnapshot(
                    snapshot = AppRuleSnapshot(
                        listOf(AppRuleAppGroup(BLOCKED_GROUP, "Blocked", listOf(BLOCKED))),
                        listOf(
                            AppRule(
                                id = "blocked-rule",
                                weekdays = (0..6).toSet(),
                                scope = AppRuleScope.forGroup(BLOCKED_GROUP),
                                allowedMinutes = 0L
                            )
                        )
                    ),
                    resetTime = newResetTime,
                    launchablePackages = setOf(OPEN, BLOCKED)
                ),
                RuntimeRevision(1L)
            ),
            repository = repository,
            outcomeSink = object : DecisionOutcomeSink {
                override fun publish(outcome: DecisionOutcome) {
                    if (outcome is DecisionOutcome.EnforcementOutcome) outcomes += outcome
                }
            },
            usageResetRepository = object : UsageResetRepository {
                override suspend fun reset(request: UsageResetRequest): UsageResetResult =
                    error("not used")
            },
            onNonFatalError = { errors += it }
        )
        try {
            observe(worker, 1L, OPEN, at(18, 4, 30))
            check(outcomes.size == 1 && repository.rows.values.single().packageName == OPEN) {
                "setup: the open app must have a recorded session, errors=$errors"
            }

            runBlocking { repository.cleanupBeforeUseDay(oldCalculator.idAt(at(18, 4, 31))) }
            check(repository.rows.isEmpty()) { "setup: the old reset time must delete the open row" }

            observe(worker, 2L, BLOCKED, at(18, 4, 32))
            observe(worker, 3L, BLOCKED, at(18, 4, 33))

            assertEquals(
                "decisions for the other app, errors=${errors.map { it.message }}",
                listOf(BLOCKED to false, BLOCKED to false),
                outcomes.drop(1).flatMap { outcome ->
                    outcome.packageDecisions.map { it.packageName to it.isAllowed }
                }
            )
        } finally {
            worker.stop(
                RecoveryOnlyStop(at(18, 4, 34), StopReason.DESTROY, LifecycleGeneration(1L))
            )
        }
    }

    /** Submits one foreground observation and returns after the worker has finished it. */
    private fun observe(
        worker: SerializedDecisionWorker,
        sourceOrder: Long,
        packageName: String,
        atMs: Long
    ) {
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
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (worker.drainSnapshot().hasWork && System.nanoTime() < deadline) Thread.yield()
        check(!worker.drainSnapshot().hasWork) { "setup: the worker did not finish $packageName" }
    }

    private val targetGroup = AppRuleAppGroup("target-group", "Target", listOf(BLOCKED))
    private val rolloverRule = AppRule(
        id = "rollover-rule",
        appGroupId = targetGroup.id,
        allowedMinutes = 0L,
        rolloverEnabled = true,
        guardianExtraTimeAllowed = true
    )

    private val yesterday = "2026-08-17"
    private val today = "2026-08-18"
    private val newDayMs = at(18, 4, 10)

    /** 이월 10분, 어제 지급 30분 중 12분 사용, 정산 안 됨. */
    private fun unsettledSettings() = Settings(
        appRuleSnapshot = AppRuleSnapshot(listOf(targetGroup), listOf(rolloverRule)),
        appRuleRolloverState = AppRuleRolloverState(
            pools = mapOf(rolloverRule.id to RuleRolloverPool(rolloverRule.id, 10L, yesterday))
        ),
        appRuleOverrideState = AppRuleOverrideState(
            useDayId = yesterday,
            grants = listOf(
                AppRuleGuardianGrant(rolloverRule.id, yesterday, at(17, 9), 30 * MINUTE_MS)
            )
        ),
        useDayResetHour = 4,
        useDayResetMinute = 0
    )

    private fun settledPoolMinutes(settings: Settings): Long = runBlocking {
        val repository = RoomLikeSessionRepository()
        val id = repository.startSession(yesterday, BLOCKED, at(17, 10))
        repository.finishSession(id, at(17, 10, 12))
        val result = AppRuleRolloverCoordinator(
            sessionRepository = repository,
            zone = { zone },
            readSettings = { settings },
            writeRolloverState = { _, _ -> true }
        ).reconcileSettlement(newDayMs)
        check(result.committed) { "setup: settlement did not commit" }
        result.settledPools.getValue(rolloverRule.id).accumulatedMinutes
    }

    @Test
    fun settlementWithoutANewDayApprovalCarriesTheUnusedGrant() {
        assertEquals(28L, settledPoolMinutes(unsettledSettings()))
    }

    @Test
    fun firstGrantOfTheNewDayBeforeSettlementKeepsYesterdaysUnusedTime() {
        val before = unsettledSettings()
        val basis = checkNotNull(
            GuardianExtraTimeGrantBasis.capture(before, rolloverRule.id, newDayMs, zone)
        ) { "setup: the rule must accept a grant" }

        val granted = GuardianExtraTimeGrantWrite.nextSettings(
            current = before,
            password = "",
            basis = basis,
            durationMinutes = 5L,
            grantedAtMs = newDayMs
        )
        check(todayGrantMillis(granted) == 5 * MINUTE_MS) { "setup: today's grant was not stored" }

        assertEquals(28L, settledPoolMinutes(granted))
        assertEquals(5 * MINUTE_MS, todayGrantMillis(granted))
    }

    @Test
    fun firstSkipOfTheNewDayBeforeSettlementKeepsYesterdaysUnusedTime() {
        val before = unsettledSettings()
        // 저장 변환은 DataStoreManager.skipAppRuleUntilWithReceipt의 updateData 안에만 있고
        // DataStoreManager는 Context가 필요하다. 그래서 그 안의 두 호출을 같은 순서로 부른다.
        val skipped = before.copy(
            appRuleOverrideState = AppRuleGuardianOverrides.skipUntil(
                AppRuleGuardianOverrides.compact(before.appRuleOverrideState, today),
                ruleId = rolloverRule.id,
                useDayId = today,
                selectedUntilMs = newDayMs + 5 * MINUTE_MS,
                nextResetAtMs = at(19, 4),
                nowMs = newDayMs
            )
        )
        check(skipped.appRuleOverrideState.skips.size == 1) { "setup: today's skip was not stored" }

        assertEquals(28L, settledPoolMinutes(skipped))
        assertEquals(1, skipped.appRuleOverrideState.skips.count { it.useDayId == today })
    }

    private fun todayGrantMillis(settings: Settings): Long =
        AppRuleGuardianOverrides.grantMillisForRule(
            settings.appRuleOverrideState, rolloverRule.id, today, Long.MAX_VALUE
        )

    /** Fails where the Room repository fails: a checkpoint for a row that no longer exists. */
    private class RoomLikeSessionRepository : CurrentUseDaySessionRepository {
        val rows = ConcurrentHashMap<Long, ForegroundSession>()
        private val nextId = AtomicLong(1L)

        override suspend fun startSession(
            useDayId: String,
            packageName: String,
            startedAtMs: Long
        ): Long {
            val id = nextId.getAndIncrement()
            rows[id] = ForegroundSession(id, useDayId, packageName, startedAtMs, null)
            return id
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

        /** Same rows as ForegroundSessionDao.deleteBeforeUseDayGeneration with generation 0. */
        override suspend fun cleanupBeforeUseDay(
            currentUseDayId: String,
            generationStartedAtMs: Long
        ) {
            rows.values.removeIf { it.useDayId < currentUseDayId }
        }
    }

    private companion object {
        const val OPEN = "com.example.open"
        const val BLOCKED = "com.example.blocked"
        const val BLOCKED_GROUP = "blocked-group"
        const val MINUTE_MS = 60_000L
    }
}
