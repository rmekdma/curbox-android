package neth.iecal.curbox.domain.apprules

import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * 만들어 낸 event 순서를 실제 [SerializedDecisionWorker]에 넣고, 저장된 사용 기록이 화면에 보인
 * 시간보다 길지 않은지 본다. 화면에 보인 구간은 step 목록만 읽어서 구한다.
 */
class UsageRecordRandomOrderTest {

    @Test
    fun recordsStayInsideTheTimeTheAppWasShown() {
        val counts = Kind.values().associateWith { 0 }.toMutableMap()
        val timeChecked = mutableListOf<Long>()
        for (seed in 1L..SEEDS) {
            val steps = generate(seed)
            kinds(steps).forEach { counts[it] = counts.getValue(it) + 1 }
            if (promisesTime(steps)) timeChecked += seed
            check(seed, steps)
        }
        println("step 수: $counts")
        println("약속 4를 본 seed ${timeChecked.size}개: $timeChecked")
        assertEquals("만들지 못한 종류", emptySet<Kind>(), counts.filterValues { it == 0 }.keys)
    }

    private fun check(seed: Long, steps: List<Step>) {
        val broken = Run().execute(steps) ?: return
        var shortest = steps.take(broken.stepsRun)
        var reason = broken
        var index = shortest.lastIndex
        while (index >= 0) {
            val candidate = shortest.filterIndexed { i, _ -> i != index }
            val again = Run().execute(candidate)
            if (again != null && again.promise == broken.promise) {
                shortest = candidate.take(again.stepsRun)
                reason = again
            }
            index = minOf(index - 1, shortest.lastIndex)
        }
        val list = shortest.mapIndexed { i, step -> "${i + 1}. $step" }.joinToString("\n")
        fail("seed $seed, 약속 ${reason.promise}: ${reason.detail}\n$list")
    }

    private fun generate(seed: Long): List<Step> {
        val random = Random(seed)
        var shown = emptyList<String>()
        // 짝수 seed는 믿을 수 없는 window 목록을 만들지 않아 약속 4까지 본다.
        val reliableOnly = seed % 2 == 0L
        return List(STEPS) {
            val action = when (random.nextInt(100)) {
                in 0..27 -> front(APPS.random(random))
                in 28..39 -> APPS.shuffled(random).let { (a, b) -> split(a, b) }
                // 보이는 app이 event를 더 보낸다. split 화면이면 양쪽 모두 보낼 수 있다.
                in 40..54 -> if (shown.isEmpty()) front(APPS.random(random))
                else Action.Look(shown.random(random), shown.toSet())
                in 55..64 -> Action.ScreenOff
                in 65..74 -> HOME
                in 75..78 -> home(listed = shown.ifEmpty { listOf(APPS.random(random)) }.random(random))
                in 79..82 -> HOME.copy(list = ListQuality.STALE)
                in 83..84 -> HOME.copy(list = ListQuality.UNKNOWN_SLOT)
                in 85..86 -> home(listed = shown.ifEmpty { listOf(APPS.random(random)) }.random(random))
                    .copy(list = ListQuality.UNKNOWN_SLOT)
                else -> Action.Refresh
            }.let {
                if (reliableOnly && it is Action.Look) it.copy(list = ListQuality.RELIABLE) else it
            }
            if (action is Action.Look && action.list == ListQuality.RELIABLE) {
                shown = (action.listed - LAUNCHER).toList()
            } else if (action == Action.ScreenOff) {
                shown = emptyList()
            }
            Step(gap(random), action)
        }
    }

    /** step 목록에 담긴 종류. 앞 step에서 보이던 app을 알아야 하는 것은 목록을 따라가며 센다. */
    private fun kinds(steps: List<Step>): List<Kind> {
        var shown = emptySet<String>()
        return steps.flatMap { step ->
            when (val action = step.action) {
                is Action.Look -> {
                    val apps = action.listed - LAUNCHER
                    val kind = when {
                        action.list == ListQuality.STALE -> Kind.STALE_LIST
                        action.list == ListQuality.UNKNOWN_SLOT -> Kind.PARTIAL_LIST
                        action.root == LAUNCHER && apps.isEmpty() -> Kind.HOME
                        action.root == LAUNCHER -> Kind.HOME_LISTING_APP
                        apps == shown -> Kind.SAME_APP
                        apps.size > 1 -> Kind.SPLIT
                        else -> Kind.FRONT
                    }
                    val sideClosed = action.list == ListQuality.RELIABLE &&
                        shown.size > 1 && apps.size == 1 && apps.single() in shown
                    if (action.list == ListQuality.RELIABLE) shown = apps
                    listOfNotNull(kind, Kind.SPLIT_SIDE_CLOSED.takeIf { sideClosed })
                }
                Action.ScreenOff -> {
                    shown = emptySet()
                    listOf(Kind.SCREEN_OFF)
                }
                Action.Refresh -> listOf(Kind.REFRESH)
            }
        }
    }

    private fun gap(random: Random): Long = when (random.nextInt(100)) {
        in 0..49 -> random.nextLong(1, 60)
        in 50..79 -> random.nextLong(60, 900)
        in 80..96 -> random.nextLong(3_600, 18_000)
        else -> random.nextLong(43_200, 72_000)
    } * 1_000L

    private sealed interface Action {
        /** 화면을 읽은 event. [root]가 event를 보낸 app이고 [listed]는 window 목록이다. */
        data class Look(
            val root: String,
            val listed: Set<String>,
            val list: ListQuality = ListQuality.RELIABLE
        ) : Action

        object ScreenOff : Action

        /** 설정 publication이 싣고 오는, window를 읽지 않은 갱신. */
        object Refresh : Action
    }

    /** window 목록을 믿을 수 있는지. 낡았거나 일부를 모르면 빠진 app이 나갔다고 할 수 없다. */
    private enum class ListQuality { RELIABLE, STALE, UNKNOWN_SLOT }

    private data class Step(val afterMs: Long, val action: Action) {
        override fun toString(): String {
            val what = when (action) {
                is Action.Look -> "${action.root}의 event, window 목록 ${action.listed}" + when (action.list) {
                    ListQuality.RELIABLE -> ""
                    ListQuality.STALE -> " (window를 하나도 읽지 못해 낡은 목록)"
                    ListQuality.UNKNOWN_SLOT -> " (모르는 window가 하나 더 있음)"
                }
                Action.ScreenOff -> "화면 끔"
                Action.Refresh -> "window를 읽지 않은 설정 갱신"
            }
            return "${afterMs / 1000}초 뒤 $what"
        }
    }

    private enum class Kind {
        FRONT, SPLIT, SAME_APP, SPLIT_SIDE_CLOSED, SCREEN_OFF, HOME, HOME_LISTING_APP,
        STALE_LIST, PARTIAL_LIST, REFRESH
    }

    private data class Broken(val promise: Int, val detail: String, val stepsRun: Int)

    private class Interval(val from: Long, var until: Long? = null) {
        override fun toString() = "[${clock(from)}, ${until?.let(::clock) ?: "지금"})"
    }

    /** step 목록만 보고 app마다 화면에 보인 구간을 구한다. */
    private class Oracle {
        val intervals = APPS.associateWith { mutableListOf<Interval>() }

        fun shown(app: String): Interval? = intervals.getValue(app).lastOrNull()?.takeIf { it.until == null }

        fun observe(action: Action, atMs: Long) {
            val visible = when (action) {
                is Action.Look -> {
                    val listed = action.listed - LAUNCHER
                    // 믿을 수 없는 목록은 app이 보인다는 것만 말하고, 나갔다는 것은 말하지 못한다.
                    if (action.list == ListQuality.RELIABLE) listed
                    else listed + APPS.filter { shown(it) != null }
                }
                Action.ScreenOff -> emptySet()
                Action.Refresh -> return
            }
            APPS.forEach { app ->
                val open = shown(app)
                if (app in visible) {
                    if (open == null) intervals.getValue(app).add(Interval(atMs))
                } else {
                    open?.until = atMs
                }
            }
        }
    }

    /** step 목록 하나를 새 worker와 저장소에서 돌린다. */
    private class Run {
        private var nowMs = START_MS
        private var sourceOrder = 0L
        private var revision = 1L
        private var hostPackage: String? = null
        private val oracle = Oracle()
        private val repository = RoomLikeRepository()
        private val errors = mutableListOf<String>()
        private val windowCache = ApplicationWindowProvenanceCache()
        private val settings = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                listOf(AppRuleAppGroup("group", "Apps", APPS)),
                listOf(AppRule(id = RULE, appGroupId = "group", allowedMinutes = 30L))
            ),
            useDayResetHour = 4,
            useDayResetMinute = 0
        )
        private var worker = newWorker(first = true)

        fun execute(steps: List<Step>): Broken? {
            try {
                steps.forEachIndexed { index, step ->
                    nowMs += step.afterMs
                    apply(step.action)
                    brokenPromise(index + 1)?.let { return it }
                }
                nowMs += QUIET_MS
                brokenPromise(steps.size)?.let { return it }
                // 화면을 꺼서 보인 구간을 모두 닫은 뒤에 길이를 견준다.
                apply(Action.ScreenOff)
                return brokenPromise(steps.size)
                    ?: if (promisesTime(steps)) lostTime(steps.size) else null
            } finally {
                stop()
            }
        }

        private fun apply(action: Action) {
            oracle.observe(action, nowMs)
            when (action) {
                is Action.Look -> {
                    // AppRuleBlocker.doAppRuleCheck는 event를 보낸 app을 기억한다.
                    if (action.root != LAUNCHER) hostPackage = action.root
                    submit(lookFacts(action))
                }
                Action.ScreenOff -> submit(screenOffFacts())
                Action.Refresh -> submit(
                    ForegroundFacts(
                        capturedAtWallMs = nowMs,
                        capturedAtElapsedMs = elapsed(),
                        signal = SignalFact(kind = ObservationKind.REFRESH),
                        displayState = DisplayState.UNLOCKED
                    ),
                    RuntimePublication(RuntimeRevision(++revision), runtime())
                )
            }
            awaitIdle()
        }

        private fun lookFacts(look: Action.Look) = ForegroundFacts(
            capturedAtWallMs = nowMs,
            capturedAtElapsedMs = elapsed(),
            signal = SignalFact(ObservationKind.REAL_EVENT, look.root, nowMs, elapsed()),
            activeRoot = ActiveRootFact(look.root, ForegroundReadState.AVAILABLE),
            // 실제 관찰처럼 cache를 거친다. 낡음 표시는 cache가 정한다.
            applicationWindows = windowCache.resolve(
                ApplicationWindowsFact(
                    packages = if (look.list == ListQuality.STALE) emptySet() else look.listed,
                    unknownSlotCount = if (look.list == ListQuality.RELIABLE) 0 else 1,
                    readState = ForegroundReadState.AVAILABLE
                ),
                elapsed()
            ),
            displayState = DisplayState.UNLOCKED
        )

        /** AppRuleBlocker.captureScreenOffObservation: 직전 app을 root로 넣고 window는 비운다. */
        private fun screenOffFacts() = ForegroundFacts(
            capturedAtWallMs = nowMs,
            capturedAtElapsedMs = elapsed(),
            signal = SignalFact(kind = ObservationKind.SCREEN_OFF, eventPackage = hostPackage),
            activeRoot = ActiveRootFact(
                hostPackage,
                if (hostPackage == null) ForegroundReadState.EMPTY else ForegroundReadState.AVAILABLE
            ),
            displayState = DisplayState.SCREEN_OFF
        )

        private fun elapsed() = nowMs - START_MS + 1_000L

        private fun submit(facts: ForegroundFacts, publication: RuntimePublication? = null) {
            sourceOrder += 1
            val result = worker.submit(
                DecisionRequest(
                    sourceOrderIdentity = SourceOrderIdentity(sourceOrder),
                    lifecycleGeneration = LifecycleGeneration(1L),
                    reason = facts.signal.kind,
                    observation = facts,
                    runtimePublication = publication
                )
            )
            check(result == SubmissionResult.ACCEPTED) { "submit: $result" }
        }

        private fun awaitIdle() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.drainSnapshot().hasWork && System.nanoTime() < deadline) Thread.yield()
            check(!worker.drainSnapshot().hasWork) { "the worker did not finish" }
        }

        private fun newWorker(first: Boolean) = SerializedDecisionWorker(
            lifecycleGeneration = LifecycleGeneration(1L),
            acceptedRuntime = AcceptedRuleRuntimeSnapshot(runtime(), RuntimeRevision(revision)),
            repository = repository,
            outcomeSink = object : DecisionOutcomeSink {
                override fun publish(outcome: DecisionOutcome) {
                    // AppRuleBlocker.observeWorkerEvaluation은 판정한 app도 기억한다.
                    if (outcome is DecisionOutcome.EvaluationReady) hostPackage = outcome.packageName
                }
            },
            usageResetRepository = object : UsageResetRepository {
                override suspend fun reset(request: UsageResetRequest): UsageResetResult =
                    error("not used")
            },
            workerScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob()),
            elapsedRealtimeMs = { elapsed() },
            onNonFatalError = { errors += it.message.orEmpty() },
            firstWorkerOfConnection = first
        )

        private fun runtime() = RuleRuntimeSnapshot(
            snapshot = settings.appRuleSnapshot,
            resetTime = UseDayResetTime(settings.useDayResetHour, settings.useDayResetMinute),
            launchablePackages = APPS.toSet(),
            evidencePolicy = ForegroundEvidencePolicySnapshot(setOf(LAUNCHER))
        )

        private fun stop() {
            worker.stop(RecoveryOnlyStop(elapsed(), StopReason.DESTROY, LifecycleGeneration(1L)))
        }

        private fun brokenPromise(stepsRun: Int): Broken? {
            fun broken(promise: Int, detail: String) =
                Broken(promise, "$detail (worker error: $errors)", stepsRun)

            APPS.forEach { app ->
                val rows = repository.allRows().filter { it.packageName == app }
                    .sortedBy { it.startedAtMs }
                val shown = oracle.intervals.getValue(app)
                rows.forEach { row ->
                    val end = row.endedAtMs ?: nowMs
                    if (shown.none { row.startedAtMs >= it.from && end <= (it.until ?: nowMs) }) {
                        return broken(1, "${row.text()} 이 $app 이 보인 구간 $shown 밖에 있다")
                    }
                }
                rows.zipWithNext().forEach { (a, b) ->
                    if (b.startedAtMs < (a.endedAtMs ?: nowMs)) {
                        return broken(2, "${a.text()} 과 ${b.text()} 이 겹친다")
                    }
                }
            }
            return null
        }

        private fun lostTime(stepsRun: Int): Broken? {
            APPS.forEach { app ->
                val stored = repository.allRows().filter { it.packageName == app }
                    .sumOf { (it.endedAtMs ?: nowMs) - it.startedAtMs }
                val visible = oracle.intervals.getValue(app)
                    .sumOf { (it.until ?: nowMs) - it.from }
                if (stored != visible) {
                    return Broken(
                        4,
                        "$app 저장 ${stored / 1000}초, 보인 시간 ${visible / 1000}초 " +
                            "${oracle.intervals.getValue(app)} (worker error: $errors)",
                        stepsRun
                    )
                }
            }
            return null
        }

        private fun ForegroundSession.text() =
            "$packageName 기록 ${clock(startedAtMs)}~${endedAtMs?.let(::clock) ?: "열림"}"
    }

    /**
     * RoomCurrentUseDaySessionRepository와 ForegroundSessionDao가 하는 일을 memory에서 한다.
     */
    private class RoomLikeRepository : CurrentUseDaySessionRepository {
        private val rows = LinkedHashMap<Long, ForegroundSession>()
        private var nextId = 1L

        fun allRows(): List<ForegroundSession> = rows.values.toList()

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
            val id = nextId++
            rows[id] = ForegroundSession(
                id, useDayId, packageName, startedAtMs, null, generationStartedAtMs, statisticsTracked
            )
            return id
        }

        override suspend fun finishSession(id: Long, endedAtMs: Long) {
            val row = rows[id] ?: return
            if (row.endedAtMs == null) rows[id] = row.copy(endedAtMs = endedAtMs)
        }

        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) {
            rows[id]?.let { rows[id] = it.copy(endedAtMs = endedAtMs) }
        }

        override suspend fun commitSessionCheckpoint(
            id: Long,
            endedAtMs: Long,
            usage: List<ForegroundUsageCheckpoint>
        ): Boolean {
            val row = checkNotNull(rows[id]) { "foreground session checkpoint row disappeared: $id" }
            rows[id] = row.copy(endedAtMs = endedAtMs)
            return true
        }

        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> =
            rows.values.filter { it.useDayId == useDayId }.sortedBy { it.startedAtMs }

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = sessionsForUseDay(useDayId).filter {
            generationStartedAtMs <= 0L || it.useDayGenerationStartedAtMs >= generationStartedAtMs
        }

        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) {
            replaceOpen({ it.useDayId == useDayId }) { endedAtMs }
        }

        override suspend fun recoverOpenSessions(useDayId: String) {
            replaceOpen({ it.useDayId == useDayId }) { it.startedAtMs }
        }

        override suspend fun recoverOpenSessionsThrough(useDayId: String) {
            replaceOpen({ it.useDayId <= useDayId }) { it.startedAtMs }
        }

        private fun replaceOpen(
            matches: (ForegroundSession) -> Boolean,
            end: (ForegroundSession) -> Long
        ) {
            rows.values.filter { it.endedAtMs == null && matches(it) }
                .forEach { rows[it.id] = it.copy(endedAtMs = end(it)) }
        }
    }

    private companion object {
        /**
         * 약속 4를 볼 수 있는 step 목록인지. 일부만 읽은 목록에서 빠진 app의 기록을 지금 code는 끝낼 수
         * 있다. 어떻게 셀지 아직 정하지 않았다(ticket 35).
         */
        private fun promisesTime(steps: List<Step>): Boolean =
            steps.none { it.action is Action.Look && it.action.list != ListQuality.RELIABLE }

        const val SEEDS = 300L
        const val STEPS = 50
        const val LAUNCHER = "launcher"
        const val RULE = "rule"
        val APPS = listOf("appA", "appB", "appC")
        val START_MS: Long = LocalDateTime.of(2026, 8, 17, 12, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

        /** 마지막 step 뒤에 아무 일 없이 흐르는 시간. */
        const val QUIET_MS = 6 * 3_600_000L

        val HOME = Action.Look(LAUNCHER, setOf(LAUNCHER))

        fun front(app: String): Action = Action.Look(app, setOf(app))

        /** Home인데 window 목록에는 아직 app이 있다. */
        fun home(listed: String) = Action.Look(LAUNCHER, setOf(LAUNCHER, listed))

        fun split(root: String, other: String) = Action.Look(root, setOf(root, other))

        fun clock(atMs: Long): String {
            val at = java.time.Instant.ofEpochMilli(atMs).atZone(ZoneId.systemDefault())
            return "%d일 %02d:%02d:%02d".format(at.dayOfMonth, at.hour, at.minute, at.second)
        }
    }
}
