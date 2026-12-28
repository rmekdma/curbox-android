package neth.iecal.curbox.domain.apprules

import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.BootAnchoredClock
import neth.iecal.curbox.utils.ClockAnchor
import neth.iecal.curbox.utils.ClockAnchorStore
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 아이가 한 부팅 안에서 기기 시계를 앞뒤로 옮겨도 판정, 사용시간, session 행이 그대로다.
 * worker에 넣는 시각은 모두 집행용 시각에서 얻는다. `passThrough`는 기기 시계를 그대로 쓰는 대조군이다.
 */
class ClockBypassTest {

    private val zone = ZoneId.systemDefault()
    private val workers = ArrayList<SerializedDecisionWorker>()
    private val machineZone = TimeZone.getDefault()

    @After
    fun restoreZoneAndClock() {
        TimeZone.setDefault(machineZone)
        EnforcementClock.installForTest(null)
    }

    @After
    fun stopWorkers() {
        workers.forEach { it.stop() }
    }

    /** 시계 점프는 [clockOffsetMs]로만 들어간다. 실제로 지난 시간은 elapsed에 그대로 남는다. */
    private class FakeDevice(startMs: Long) {
        private val bootedAtMs = startMs - 3_600_000L
        var trueNowMs = startMs
            private set
        var clockOffsetMs = 0L
        val wallMs get() = trueNowMs + clockOffsetMs
        val elapsedMs get() = trueNowMs - bootedAtMs

        fun pass(ms: Long) {
            trueNowMs += ms
        }
    }

    private class MemoryAnchorStore : ClockAnchorStore {
        private var anchor: ClockAnchor? = null
        override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
            decide(anchor)?.also { anchor = it }
    }

    /** One device with its repository, settings and worker. */
    private inner class Phone(var settings: Settings, startMs: Long, passThrough: Boolean) {
        val device = FakeDevice(startMs)
        val clock = BootAnchoredClock(
            { device.wallMs }, { device.elapsedMs }, { 1 }, MemoryAnchorStore()
        )
        val now: () -> Long = if (passThrough) ({ device.wallMs }) else clock::nowMs
        val repository = RoomLikeSessionRepository()
        private val outcomes = ConcurrentLinkedQueue<DecisionOutcome>()
        private var sourceOrder = 0L
        private val worker: SerializedDecisionWorker

        init {
            now()
            val accepted = settings
            check(accepted.appRuleSnapshot.validate().isEmpty()) { "setup: ${accepted.appRuleSnapshot.validate()}" }
            worker = SerializedDecisionWorker(
                firstWorkerOfConnection = false,
                acceptedRuntime = AcceptedRuleRuntimeSnapshot(
                    RuleRuntimeSnapshot(
                        snapshot = accepted.appRuleSnapshot,
                        resetTime = UseDayResetTime(accepted.useDayResetHour, accepted.useDayResetMinute),
                        useDayGenerationStartedAtMs = accepted.useDayGenerationStartedAtMs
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
                onNonFatalError = {},
                coordinator = AppRuleRolloverCoordinator(
                    sessionRepository = repository,
                    wallClockMs = now,
                    zone = { zone },
                    readSettings = { settings },
                    writeRolloverState = { state, _ ->
                        settings = settings.copy(appRuleRolloverState = state)
                        true
                    }
                )
            ).also { workers.add(it) }
        }

        fun observe(packageName: String) {
            val wall = now()
            val elapsed = device.elapsedMs
            sourceOrder += 1
            val accepted = worker.submit(
                DecisionRequest(
                    sourceOrderIdentity = SourceOrderIdentity(sourceOrder),
                    reason = ObservationKind.REAL_EVENT,
                    observation = ForegroundFacts(
                        capturedAtWallMs = wall,
                        capturedAtElapsedMs = elapsed,
                        signal = SignalFact(
                            kind = ObservationKind.REAL_EVENT,
                            eventPackage = packageName,
                            eventWallMs = wall,
                            eventElapsedMs = elapsed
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
            awaitIdle()
        }

        fun settle() {
            val accepted = worker.submitSettlement(SettlementRequest(now()))
            check(accepted == SubmissionResult.ACCEPTED) { "setup: settlement was $accepted" }
            awaitIdle()
        }

        fun evaluate(packageName: String): AppRulesEvaluation {
            val nowMs = now()
            val calculator = ConfigurableUseDayCalculator(zone, settings.useDayResetTime)
            return AppRuleEvaluator.evaluate(
                snapshot = settings.appRuleSnapshot,
                packageName = packageName,
                useDayId = calculator.idAt(nowMs),
                sessions = repository.rows.values.toList(),
                nowMs = nowMs,
                zone = zone,
                useDayCalculator = calculator,
                overrides = settings.appRuleOverrideState
            )
        }

        fun usedMinutes(): Long =
            evaluate(OPEN).evaluations.single { it.ruleId == OPEN_RULE }.usedMillis / 60_000L

        /** The decisions published since the last call. */
        fun takeDecisions(): List<Pair<String, AppRulesEvaluation>> = generateSequence { outcomes.poll() }
            .filterIsInstance<DecisionOutcome.EnforcementOutcome>()
            .flatMap { outcome -> outcome.packageDecisions.map { it.packageName to it.evaluation } }
            .toList()

        private fun awaitIdle() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.drainSnapshot().hasWork && System.nanoTime() < deadline) Thread.yield()
            check(!worker.drainSnapshot().hasWork) { "setup: the worker did not finish" }
        }
    }

    private fun settings() = Settings(
        appRuleSnapshot = AppRuleSnapshot(
            listOf(
                AppRuleAppGroup("open-group", "Open", listOf(OPEN)),
                AppRuleAppGroup("other-group", "Other", listOf(OTHER))
            ),
            listOf(
                AppRule(
                    id = OPEN_RULE,
                    name = "open",
                    appGroupId = "open-group",
                    allowedMinutes = 30L,
                    rolloverEnabled = true,
                    unlockDays = (0..6).toSet(),
                    guardianExtraTimeAllowed = true
                ),
                AppRule(id = "other-rule", name = "other", appGroupId = "other-group", allowedMinutes = 90L)
            )
        ),
        appRuleOverrideState = AppRuleOverrideState(
            useDayId = TODAY,
            grants = listOf(AppRuleGuardianGrant(OPEN_RULE, TODAY, at(18, 8, 0), 10 * MINUTE_MS))
        ),
        useDayResetHour = 4,
        useDayResetMinute = 0
    )

    private fun phoneAfter30Minutes(passThrough: Boolean): Phone {
        val phone = Phone(settings(), at(18, 9, 0), passThrough)
        phone.settle()
        phone.device.pass(60 * MINUTE_MS)
        phone.observe(OPEN)
        phone.device.pass(30 * MINUTE_MS)
        phone.observe(OTHER)
        phone.device.pass(MINUTE_MS)
        assertEquals("setup: 30분을 썼다", 30L, phone.usedMinutes())
        return phone
    }

    private fun usedAfterForwardOneDayAndBack(passThrough: Boolean): Long {
        val phone = phoneAfter30Minutes(passThrough)
        phone.device.clockOffsetMs = DAY_MS
        phone.settle()
        phone.device.clockOffsetMs = 0L
        phone.device.pass(MINUTE_MS)
        return phone.usedMinutes()
    }

    private fun usedAfterSettingBackBeforeTodaysUse(passThrough: Boolean): Long {
        val phone = phoneAfter30Minutes(passThrough)
        phone.device.clockOffsetMs = at(18, 5, 0) - phone.device.trueNowMs
        return phone.usedMinutes()
    }

    @Test
    fun clockForwardOneDayAndBackKeepsTodaysUsage() {
        assertEquals(30L, usedAfterForwardOneDayAndBack(passThrough = false))
        assertEquals("대조군: 기기 시계로는 지워진다", 0L, usedAfterForwardOneDayAndBack(passThrough = true))
    }

    @Test
    fun clockSetBackBeforeTodaysUseKeepsTodaysUsage() {
        assertEquals(30L, usedAfterSettingBackBeforeTodaysUse(passThrough = false))
        assertEquals("대조군: 기기 시계로는 사라진다", 0L, usedAfterSettingBackBeforeTodaysUse(passThrough = true))
    }

    @Test
    fun movingTheDeviceZoneKeepsTodaysUsage() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"))
        val nine = LocalDateTime.of(2027, 8, 18, 9, 0)
            .atZone(ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()
        val phone = Phone(settings(), nine, passThrough = false)
        EnforcementClock.installForTest(phone.clock)
        phone.observe(OPEN)
        phone.device.pass(30 * MINUTE_MS)
        phone.observe(OTHER)
        phone.takeDecisions()

        // 17:30 on the 17th there, so another use day.
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        phone.device.pass(MINUTE_MS)
        phone.observe(OPEN)

        val used = phone.takeDecisions().last { it.first == OPEN }.second
            .evaluations.single { it.ruleId == OPEN_RULE }.usedMillis
        assertEquals(30L, used / MINUTE_MS)
        assertEquals(setOf(TODAY), phone.repository.rows.values.map { it.useDayId }.toSet())
    }

    private data class Run(val operations: List<String>, val states: List<String>, val verdicts: Set<Boolean>)

    private fun run(seed: Int, jumps: Boolean, passThrough: Boolean = false): Run {
        val operationRandom = Random(seed)
        val jumpRandom = Random(seed * 31 + 1)
        val phone = Phone(settings(), at(18, 9, 0), passThrough)
        val operations = ArrayList<String>()
        val states = ArrayList<String>()
        val verdicts = HashSet<Boolean>()
        repeat(STEPS) {
            if (jumps && jumpRandom.nextBoolean()) {
                phone.device.clockOffsetMs = jumpRandom.nextLong(-40 * DAY_MS, 40 * DAY_MS)
            }
            phone.device.pass(1_000L)
            val app = if (operationRandom.nextBoolean()) OPEN else OTHER
            operations += when (operationRandom.nextInt(5)) {
                0 -> "open $app".also { phone.observe(app) }
                1 -> {
                    val minutes = operationRandom.nextInt(1, if (operationRandom.nextInt(6) == 0) 900 else 30)
                    phone.device.pass(minutes * MINUTE_MS)
                    "use $minutes"
                }
                2 -> "leave".also { phone.observe(HOME) }
                3 -> "settle".also { phone.settle() }
                else -> "evaluate $app".also { states += "asked ${phone.evaluate(app)}" }
            }
            val decisions = phone.takeDecisions()
            decisions.mapTo(verdicts) { it.second.isAllowed }
            states += listOf(
                "decisions $decisions",
                "open ${phone.evaluate(OPEN)}",
                "other ${phone.evaluate(OTHER)}",
                "rows ${phone.repository.rows.values.sortedBy { row -> row.id }}",
                "rollover ${phone.settings.appRuleRolloverState}"
            ).joinToString("\n")
        }
        return Run(operations, states, verdicts)
    }

    @Test
    fun deviceClockJumpsChangeNoDecisionUsageOrSessionRow() {
        val verdicts = HashSet<Boolean>()
        for (seed in 1..SEEDS) {
            val calm = run(seed, jumps = false)
            verdicts += calm.verdicts
            val jumpy = run(seed, jumps = true)
            val first = calm.states.indices.firstOrNull { calm.states[it] != jumpy.states[it] }
            assertEquals(
                "seed=$seed operations=${calm.operations}",
                first?.let { calm.states[it] },
                first?.let { jumpy.states[it] }
            )
        }
        assertEquals("허용과 거부가 모두 나와야 판정을 비교한 것이다", setOf(true, false), verdicts)
    }

    @Test
    fun theSameJumpsChangeTheResultOnTheDeviceClock() {
        assertNotEquals(
            "대조군: 점프가 결과를 바꾸지 않으면 위 test는 아무것도 지키지 않는다",
            (1..SEEDS).map { run(it, jumps = false, passThrough = true).states },
            (1..SEEDS).map { run(it, jumps = true, passThrough = true).states }
        )
    }

    private fun at(day: Int, hour: Int, minute: Int): Long =
        LocalDateTime.of(2027, 8, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    /**
     * Fails where the Room repository fails (a checkpoint for a row that no longer exists) and
     * deletes the rows that ForegroundSessionDao.deleteBeforeUseDayGeneration deletes.
     */
    private class RoomLikeSessionRepository : CurrentUseDaySessionRepository {
        val rows = ConcurrentHashMap<Long, ForegroundSession>()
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
        ) = Unit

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

        override suspend fun cleanupBeforeUseDay(
            currentUseDayId: String,
            generationStartedAtMs: Long
        ) {
            rows.values.removeIf {
                it.useDayId < currentUseDayId ||
                    (it.useDayId == currentUseDayId && generationStartedAtMs > 0L &&
                        it.useDayGenerationStartedAtMs < generationStartedAtMs)
            }
        }
    }

    private companion object {
        const val OPEN = "com.example.open"
        const val OTHER = "com.example.other"
        const val HOME = "com.example.home"
        const val OPEN_RULE = "open-rule"
        const val TODAY = "2027-08-18"
        const val MINUTE_MS = 60_000L
        const val DAY_MS = 24 * 60 * MINUTE_MS
        const val SEEDS = 30
        const val STEPS = 40
    }
}
