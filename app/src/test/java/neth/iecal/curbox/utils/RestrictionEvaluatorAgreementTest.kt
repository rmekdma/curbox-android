package neth.iecal.curbox.utils

import com.google.gson.Gson
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random
import neth.iecal.curbox.data.models.AppGroupEditMode
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRestConfig
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.domain.apprules.AppGroupMembershipTimeline
import neth.iecal.curbox.domain.apprules.AppRuleEvaluator
import neth.iecal.curbox.domain.apprules.AppRuleRolloverPolicy
import neth.iecal.curbox.domain.apprules.GuardianApprovalSelection
import neth.iecal.curbox.domain.apprules.RestCycleTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 설정 변경 지연 없이 바로 적용되는 변경이 막힌 앱을 열지 않는지, 만들어 낸 설정과 사용 기록으로
 * [RestrictionComparator]와 [AppRuleEvaluator]를 견준다. 기대값은 따로 계산하지 않는다.
 *
 * 약속:
 * 1. 비교가 true면 같은 앱, 시각, 사용 기록, 보호자 상태에서 old가 막는 앱은 new도 막는다.
 * 2. 유효한 s에서 `appRuleSnapshots(s, s)`는 true다.
 * 3. a→b와 b→c가 true면 a→c에도 약속 1이 성립한다.
 *
 * 저장은 `DataStoreManager.updateGated`처럼 한다. 비교는 편집 화면이 만든 값(이전 membership 이력이
 * 그대로)으로 하고, 판정은 [AppGroupMembershipTimeline]을 적용한 값으로 한다.
 */
class RestrictionEvaluatorAgreementTest {

    @Test
    fun allowanceChangesNeverOpenABlockedApp() = runSlice(focus = listOf(Field.ALLOWANCE), all = listOf(Field.ALLOWANCE))

    @Test
    fun scheduleAndRuleListChangesNeverOpenABlockedApp() {
        val focus = listOf(Field.ACTIVE, Field.RULE_ADD, Field.RULE_REMOVE, Field.WEEKDAYS, Field.TIME_RANGES)
        runSlice(focus, listOf(Field.ALLOWANCE) + focus)
    }

    @Test
    fun scopeAndGroupChangesNeverOpenABlockedApp() {
        val focus = listOf(Field.INCLUDE_ALL, Field.INCLUDED, Field.EXCLUDED, Field.GROUP_APPS, Field.GROUP_ADD, Field.GROUP_DELETE)
        runSlice(focus, listOf(Field.ALLOWANCE, Field.TIME_RANGES, Field.WEEKDAYS) + focus, earlierEdits = true)
    }

    @Test
    fun contributorChangesNeverOpenABlockedApp() {
        val focus = listOf(
            Field.CONTRIBUTORS, Field.CONDITION, Field.TOTAL_MINUTES, Field.GROUP_MINUTES, Field.EARNED, Field.STALE_ID
        )
        val shared = listOf(Field.ALLOWANCE, Field.GROUP_APPS, Field.GROUP_DELETE, Field.GROUP_ADD)
        runSlice(focus + shared, shared + focus, contributors = true)
    }

    @Test
    fun guardianExtraTimeChangesNeverOpenABlockedApp() {
        val focus = listOf(Field.GUARDIAN)
        runSlice(focus, listOf(Field.ALLOWANCE, Field.TIME_RANGES, Field.ACTIVE, Field.INCLUDED) + focus)
    }

    /**
     * 이월과 잠금 해제 요일은 [AppRuleEvaluator]가 읽지 않는다. 같은 pool과 같은 날마다의 남은 시간을
     * [AppRuleRolloverPolicy]로 정산하고, 오늘 보호자가 꺼내 줄 수 있는 누적 시간
     * ([GuardianApprovalSelection])이 new에서 더 많아지지 않는지 본다. 변경 전 날들은 old 규칙으로 정산한다.
     */
    @Test
    fun rolloverChangesNeverOfferMoreAccumulatedTime() {
        var kept = 0
        var keptWithTime = 0
        var caught = 0
        for (seed in 1L..SEEDS) {
            val case = rolloverCase(Random(seed))
            if (case.sameOrStricter()) {
                kept++
                if (case.offered(case.old) > 0L) keptWithTime++
                if (case.offered(case.new) > case.offered(case.old)) {
                    throw AssertionError("seed $seed: 바로 적용되는 변경이 누적 시간을 늘린다\n${shrunk(case)}")
                }
            } else if (case.offered(case.new) > case.offered(case.old)) {
                caught++
            }
        }
        println("이월: 비교 true $kept (old가 누적 시간을 주는 $keptWithTime), 비교 false이고 new가 더 주는 $caught")
        assertTrue(keptWithTime > 0)
        assertTrue(caught > 0)
    }

    private data class RolloverCase(
        val old: AppRule,
        val new: AppRule,
        val firstDay: LocalDate,
        val poolMinutes: Long,
        /** 날마다 남긴 보호자 추가시간. 첫 항목이 [firstDay]다. */
        val unused: List<Long>,
        /** [firstDay]에서 며칠 뒤에 저장했는지. */
        val changedAfter: Int
    ) {
        private fun snapshot(rule: AppRule) =
            AppRuleSnapshot(listOf(AppRuleAppGroup("g1", "g1", listOf("a"))), listOf(rule))

        fun sameOrStricter() = RestrictionComparator.appRuleSnapshots(snapshot(old), snapshot(new))

        fun offered(afterChange: AppRule): Long {
            val byDay = unused.indices.associate { firstDay.plusDays(it.toLong()).toString() to unused[it] }
            fun settle(pool: RuleRolloverPool, rule: AppRule, day: LocalDate) =
                AppRuleRolloverPolicy.reconcileSettlement(pool, rule, day.toString(), unusedMinutesByDay = byDay).pool
            val today = firstDay.plusDays(unused.size.toLong())
            val start = RuleRolloverPool(old.id, poolMinutes, firstDay.toString())
            val atChange = settle(start, old, firstDay.plusDays(changedAfter.toLong()))
            val state = GuardianApprovalSelection.resolveAccumulatedButtonState(
                afterChange, settle(atChange, afterChange, today), today.toString()
            )
            return if (state.isVisible) state.accumulatedMinutes else 0L
        }
    }

    private fun rolloverCase(random: Random): RolloverCase {
        fun days() = (0..6).filter { random.nextInt(3) == 0 }.toSet()
        val old = AppRule(
            id = "r1",
            name = "r1",
            appGroupId = "g1",
            rolloverEnabled = random.nextInt(4) != 0,
            unlockDays = days().ifEmpty { setOf(random.nextInt(7)) }
        )
        val new = if (random.nextInt(4) == 0) {
            old.copy(rolloverEnabled = !old.rolloverEnabled)
        } else {
            val day = if (random.nextBoolean()) old.unlockDays.random(random) else random.nextInt(7)
            val next = if (day in old.unlockDays) old.unlockDays - day else old.unlockDays + day
            val removes = next.size < old.unlockDays.size
            old.copy(
                unlockDays = if (removes && Removed.REMOVE_UNLOCK_DAY in removedInputs) old.unlockDays
                else next.ifEmpty { old.unlockDays }
            )
        }
        val unused = List(1 + random.nextInt(10)) { listOf(0L, 5L, 10L).random(random) }
        return RolloverCase(
            old, new, FIRST_DATE.plusDays(random.nextLong(7)),
            listOf(0L, 7L).random(random), unused, random.nextInt(unused.size + 1)
        )
    }

    private fun shrunk(found: RolloverCase): String {
        fun opens(case: RolloverCase) = case.sameOrStricter() && case.offered(case.new) > case.offered(case.old)
        var case = found
        while (true) {
            case = sequence {
                if (case.poolMinutes > 0L) yield(case.copy(poolMinutes = 0L))
                if (case.unused.size > 1) {
                    yield(case.copy(unused = case.unused.dropLast(1), changedAfter = minOf(case.changedAfter, case.unused.size - 1)))
                    yield(case.copy(
                        firstDay = case.firstDay.plusDays(1),
                        unused = case.unused.drop(1),
                        changedAfter = maxOf(case.changedAfter - 1, 0)
                    ))
                }
                if (case.changedAfter > 0) yield(case.copy(changedAfter = case.changedAfter - 1))
                case.unused.indices.filter { case.unused[it] > 0L }.forEach { index ->
                    yield(case.copy(unused = case.unused.toMutableList().apply { set(index, 0L) }))
                }
            }.firstOrNull(::opens) ?: break
        }
        val dates = case.unused.indices.joinToString { "${case.firstDay.plusDays(it.toLong()).dayOfWeek}: ${case.unused[it]}분" }
        return "old 이월 ${case.old.rolloverEnabled} 해제 요일 ${case.old.unlockDays} (0=일요일)\n" +
            "new 이월 ${case.new.rolloverEnabled} 해제 요일 ${case.new.unlockDays}\n" +
            "처음 pool ${case.poolMinutes}분, 날마다 남긴 시간 $dates\n" +
            "첫날에서 ${case.changedAfter}일 뒤 저장, 오늘 ${case.firstDay.plusDays(case.unused.size.toLong()).dayOfWeek}, " +
            "old ${case.offered(case.old)}분, new ${case.offered(case.new)}분"
    }

    /** 약속 3. 두 번 저장한다. 둘째 저장은 첫 저장이 남긴 설정과 membership 이력 위에서 한다. */
    @Test
    fun twoImmediateSavesInARowNeverOpenABlockedApp() {
        val all = Field.entries.toList()
        runSlice(all, all, contributors = true, twoSaves = true)
    }

    /**
     * 휴식 규칙은 [RestCycleTracker]가 판정한다. 같은 화면 순서를 old만 본 tracker와, 중간에 new로 바꾼
     * tracker에 넣는다. 적용 시간과 범위는 [AppRuleEvaluator]에서 받고, 사용 시간이 `usageLimitMinutes`에
     * 닿았는지는 `SerializedDecisionWorker.applyRestCycles`의 식을 여기에 옮겨 적었다. worker가 화면을 읽어
     * mode를 만드는 `observeRest`도 옮겨 적은 것이다(guardian, 건너뛰기, 알 수 없는 화면은 없다).
     */
    @Test
    fun restRuleChangesNeverOpenABlockedApp() {
        val kept = RestField.entries.associateWith { 0 }.toMutableMap()
        val caught = RestField.entries.associateWith { 0 }.toMutableMap()
        for (seed in 1L..SEEDS) {
            val case = restCase(Random(seed))
            if (!case.valid()) continue
            val sameOrStricter = case.sameOrStricter()
            val run = case.run()
            assertTrue("seed $seed, 약속 2", RestrictionComparator.appRuleSnapshots(case.snapshot(case.old), case.snapshot(case.old)))
            if (sameOrStricter && run.opened != null) throw AssertionError("seed $seed: ${shrunk(case)}")
            if (!run.oldBlocked) continue
            case.fields.forEach { field ->
                if (sameOrStricter) kept[field] = kept.getValue(field) + 1
                else if (run.opened != null) caught[field] = caught.getValue(field) + 1
            }
        }
        if (Removed.SHORTEN_REST_WINDOW !in removedInputs) {
            val case = shortenedRestWindowCase()
            if (case.sameOrStricter() && case.run().opened != null) throw AssertionError("손으로 만든 순서: ${shrunk(case)}")
        }
        println("휴식: 비교 true이고 old가 막은 수: $kept")
        println("휴식: 비교 false이고 old는 막고 new는 연 수: $caught")
        // 뺀 입력 때문에 비교가 true인 변경이 남지 않는 field
        val gone = buildSet {
            if (Removed.WIDEN_REST_SCOPE in removedInputs) add(RestField.SCOPE)
            if (Removed.RAISE_REQUIRED_REST in removedInputs) add(RestField.REQUIRED_REST)
            if (Removed.SHORTEN_REST_WINDOW in removedInputs) add(RestField.REST_WINDOW)
        }
        assertEquals("만들지 못한 field", gone, kept.filterValues { it == 0 }.keys)
    }

    private enum class RestField { USAGE_LIMIT, REST_WINDOW, REQUIRED_REST, SCOPE, ACTIVE, SCHEDULE }

    /** [afterMin]분 뒤 [app]이 화면에 있다. null이면 화면을 끈다. */
    private data class Screen(val afterMin: Int, val app: String?)

    private data class RestRun(val oldBlocked: Boolean, val opened: String?)

    private data class RestCase(
        val old: AppRule,
        val new: AppRule,
        val fields: Set<RestField>,
        val screens: List<Screen>,
        /** 이 번째 화면부터 new다. */
        val changeAt: Int
    ) {
        fun snapshot(rule: AppRule) = AppRuleSnapshot(
            listOf(AppRuleAppGroup("g1", "g1", listOf("a")), AppRuleAppGroup("g2", "g2", listOf("b"))),
            listOf(rule)
        ).normalized()

        fun valid() = snapshot(old).isValid && snapshot(new).isValid

        fun sameOrStricter() = RestrictionComparator.appRuleSnapshots(snapshot(old), snapshot(new))

        fun run(): RestRun {
            val useDayId = FIRST_DATE.toString()
            val start = CALCULATOR.windowFor(useDayId).first
            val before = RestCycleTracker()
            val after = RestCycleTracker()
            var minute = 0
            var oldBlocked = false
            screens.forEachIndexed { index, screen ->
                minute += screen.afterMin
                val elapsed = minute * 60_000L
                val now = start + elapsed
                val current = if (index < changeAt) old else new

                fun blocked(rule: AppRule, tracker: RestCycleTracker, app: String): Boolean {
                    val limit = requireNotNull(rule.restConfig).usageLimitMinutes * 60_000L
                    return AppRuleEvaluator.evaluate(
                        snapshot = snapshot(rule), packageName = app, useDayId = useDayId, sessions = emptyList(),
                        nowMs = now, zone = ZONE, useDayCalculator = CALCULATOR, availablePackages = APPS.toSet()
                    ).evaluations.any { it.isActive && tracker.usedMillis(it.ruleId) >= limit }
                }

                fun observe(rule: AppRule, tracker: RestCycleTracker, app: String) {
                    val configs = if (rule.isActive) mapOf(rule.id to requireNotNull(rule.restConfig)) else emptyMap()
                    val using = app.isNotEmpty() && app in rule.effectiveScope().resolve(
                        snapshot(rule).appGroups, APPS.toSet(), atMs = now, foregroundPackageFallback = app
                    )
                    tracker.observe(configs, configs.keys.associateWith { using }, elapsed)
                }

                // 막힌 앱은 화면에 남지 못한다. 첫 차이가 나기 전까지는 두 쪽이 같은 앱을 막는다.
                var app = screen.app.orEmpty()
                observe(old, before, app)
                observe(current, after, app)
                if (app.isNotEmpty() && blocked(current, after, app)) {
                    app = ""
                    observe(old, before, app)
                    observe(current, after, app)
                }
                APPS.filter { blocked(old, before, it) }.forEach {
                    oldBlocked = true
                    if (index >= changeAt && !blocked(current, after, it)) return RestRun(true, it)
                }
            }
            return RestRun(oldBlocked, null)
        }
    }

    /** 생성한 입력으로는 나오지 않는 [Removed.SHORTEN_REST_WINDOW] 반례. */
    private fun shortenedRestWindowCase(): RestCase {
        val old = AppRule(
            id = "r1",
            name = "r1",
            scope = AppRuleScope.forGroup("g1"),
            guardianExtraTimeAllowed = false,
            restConfig = AppRuleRestConfig(13, 20, 5)
        )
        val screens = listOf(
            Screen(0, "a"), Screen(1, null), Screen(3, "a"), Screen(11, null),
            Screen(2, "a"), Screen(1, null), Screen(3, "a"), Screen(12, null)
        )
        return RestCase(old, old.copy(restConfig = AppRuleRestConfig(13, 12, 5)), setOf(RestField.REST_WINDOW), screens, 0)
    }

    private fun restCase(random: Random): RestCase {
        fun config(): AppRuleRestConfig {
            val window = listOf(10L, 20L).random(random)
            return AppRuleRestConfig(listOf(2L, 5L, 13L).random(random), window, listOf(3L, 5L, 10L).random(random))
        }
        val includeAll = random.nextInt(4) == 0
        val old = AppRule(
            id = "r1",
            name = "r1",
            scope = AppRuleScope(
                includeAllApps = includeAll,
                includedGroupIds = if (includeAll) emptySet() else setOf(listOf("g1", "g2").random(random)),
                excludedGroupIds = if (includeAll && random.nextBoolean()) setOf("g2") else emptySet()
            ),
            timeRanges = listOf(if (random.nextInt(3) != 0) AppRuleTimeRange(0, 0) else AppRuleTimeRange(240, 260)),
            guardianExtraTimeAllowed = false,
            restConfig = config()
        )
        var new = old
        val fields = mutableSetOf<RestField>()
        repeat(1 + if (random.nextInt(3) == 0) 1 else 0) {
            val field = RestField.entries.random(random)
            val rest = requireNotNull(new.restConfig)
            fun step(value: Long) = maxOf(1L, value + listOf(-2L, -1L, 1L, 2L).random(random))
            val next = when (field) {
                RestField.USAGE_LIMIT -> new.copy(restConfig = rest.copy(usageLimitMinutes = step(rest.usageLimitMinutes)))
                RestField.REST_WINDOW -> {
                    val window = maxOf(1L, rest.restWindowMinutes + listOf(-12L, -8L, -5L, -2L, -1L, 1L, 2L).random(random))
                    if (window < rest.restWindowMinutes && Removed.SHORTEN_REST_WINDOW in removedInputs) new
                    else new.copy(restConfig = rest.copy(restWindowMinutes = window))
                }
                RestField.REQUIRED_REST -> {
                    val required = step(rest.requiredRestMinutes)
                    if (required > rest.requiredRestMinutes && Removed.RAISE_REQUIRED_REST in removedInputs) new
                    else new.copy(restConfig = rest.copy(requiredRestMinutes = required))
                }
                RestField.SCOPE -> {
                    val scope = new.scope
                    val changed = if (scope.includeAllApps) {
                        if (random.nextInt(4) == 0) AppRuleScope.forGroup("g1")
                        else scope.copy(excludedGroupIds = toggled(scope.excludedGroupIds, listOf("g1", "g2").random(random)))
                    } else if (random.nextInt(4) == 0) {
                        AppRuleScope.allApps()
                    } else {
                        scope.copy(includedGroupIds = toggled(scope.includedGroupIds, listOf("g1", "g2").random(random)))
                    }
                    val widens = !RestrictionComparator.appRuleScopeSameOrWider(
                        new.copy(scope = changed), new, snapshot(), snapshot()
                    )
                    if (widens && Removed.WIDEN_REST_SCOPE in removedInputs) new else new.copy(scope = changed)
                }
                RestField.ACTIVE -> new.copy(isActive = !new.isActive)
                RestField.SCHEDULE -> new.copy(
                    timeRanges = listOf(listOf(AppRuleTimeRange(0, 0), AppRuleTimeRange(240, 260), AppRuleTimeRange(245, 260)).random(random))
                )
            }
            if (next != new) fields += field
            new = next
        }
        val screens = List(2 + random.nextInt(24)) {
            Screen(1 + random.nextInt(if (random.nextInt(4) == 0) 14 else 4), listOf("a", "a", "b", "b", "c", null, null).random(random))
        }
        return RestCase(old, new, fields, screens, random.nextInt(screens.size))
    }

    private fun snapshot() = listOf(AppRuleAppGroup("g1", "g1", listOf("a")), AppRuleAppGroup("g2", "g2", listOf("b")))

    private fun shrunk(found: RestCase): String {
        fun opens(case: RestCase) = case.valid() && case.sameOrStricter() && case.run().opened != null
        var case = found
        while (true) {
            case = sequence {
                case.screens.indices.forEach { index ->
                    val changeAt = if (index < case.changeAt) case.changeAt - 1 else case.changeAt
                    yield(case.copy(screens = case.screens.filterIndexed { i, _ -> i != index }, changeAt = changeAt))
                }
                case.screens.indices.filter { case.screens[it].afterMin > 1 }.forEach { index ->
                    val screen = case.screens[index]
                    yield(case.copy(screens = case.screens.toMutableList().apply { set(index, screen.copy(afterMin = screen.afterMin - 1)) }))
                }
                if (case.changeAt > 0) yield(case.copy(changeAt = case.changeAt - 1))
            }.firstOrNull(::opens) ?: break
        }
        return "바로 적용되는 휴식 규칙 변경이 ${case.run().opened} 앱을 연다\nold ${case.old.scope} ${case.old.restConfig}\n" +
            "new ${case.new.scope} ${case.new.restConfig}\n" +
            case.screens.mapIndexed { index, screen ->
                (if (index == case.changeAt) "여기서 new 저장\n" else "") +
                    "${screen.afterMin}분 뒤 ${screen.app ?: "화면 끔"}"
            }.joinToString("\n")
    }

    private fun runSlice(
        focus: List<Field>,
        all: List<Field>,
        earlierEdits: Boolean = false,
        contributors: Boolean = false,
        twoSaves: Boolean = false
    ) {
        val kept = focus.associateWith { 0 }.toMutableMap()
        val caught = focus.associateWith { 0 }.toMutableMap()
        for (seed in 1L..SEEDS) {
            val random = Random(seed)
            var world = generate(random, focus, all, earlierEdits, contributors)
            if (twoSaves) world = thenSaveAgain(random, world, all)
            val result = check(world) ?: continue
            assertTrue("seed $seed, 약속 2", result.reflexive)
            if (result.opened != null && result.sameOrStricter) throw AssertionError(shrunk(seed, world))
            if (!result.oldBlocks) continue
            result.fields.filter { it in kept }.forEach { field ->
                if (result.sameOrStricter) kept[field] = kept.getValue(field) + 1
                else if (result.opened != null) caught[field] = caught.getValue(field) + 1
            }
        }
        println("비교 true이고 old가 막은 수: $kept")
        println("비교 false이고 old는 막고 new는 연 수: $caught")
        assertEquals("만들지 못한 field", emptySet<Field>(), kept.filterValues { it == 0 }.keys)
    }

    /**
     * 반례가 나와 만드는 입력에서 뺀 것. production code를 고치면 여기서 지운다. [removedInputs]에서
     * 하나를 빼고 돌리면 그 반례가 다시 나온다.
     */
    private enum class Removed {
        /**
         * 앞선 저장이 오늘 "지금부터"로 바꾸거나 만든 앱 그룹. 비교는 지금의 `selectedPackages`만 보고
         * (RestrictionComparator.kt:173, 245) 판정은 사용 시각의 membership을 본다
         * (AppRuleEvaluator.kt:348, 219). 그런 그룹으로 규칙이 옮겨 가면 그 전 사용이 빠지고, "오늘
         * 사용일 처음부터"로 다시 저장하면 앞서 지연을 거쳐 뺀 앱의 오늘 사용까지 빠진다.
         */
        GROUP_CHANGED_TODAY,
        /** 앱 그룹을 "지금부터"로 만들면서 같은 저장에서 규칙이 그 그룹을 가리키게 하기. 이유는 위와 같다. */
        REFERENCE_TO_GROUP_CREATED_NOW,
        /**
         * 기여 앱 그룹을 빼면서 그 그룹의 조건 시간은 map에 남기기. 비교는 map만 보고
         * (RestrictionComparator.kt:206-212) 판정은 기여 그룹 id만 돈다(AppRuleEvaluator.kt:243).
         */
        LEFTOVER_GROUP_MINUTES,
        /**
         * 조건과 적립이 모두 꺼진 규칙에서 없는 기여 그룹 id 빼기. 판정은 그 id 하나로 앱을 막는데
         * (AppRuleEvaluator.kt:422) 비교는 그보다 먼저 true를 돌려준다(RestrictionComparator.kt:221).
         */
        REMOVE_STALE_CONTRIBUTOR,
        /**
         * 다른 기여 그룹에 이미 있는 앱을, 따로 조건 시간이 있는 기여 그룹에도 넣기. 비교는 기여 앱의
         * 합집합만 보고(RestrictionComparator.kt:230) 판정은 그룹마다 조건을 본다
         * (AppRuleEvaluator.kt:251-267). 다른 그룹에서 쓴 시간이 이 그룹의 조건을 채운다.
         */
        SHARE_APP_INTO_CONDITION_GROUP,
        /**
         * 이월 잠금 해제 요일 빼기. 비교는 부분집합이면 true지만(RestrictionComparator.kt:158) 해제 요일
         * 다음 날에 pool을 비우므로(AppRuleRolloverPolicy.kt settleDayTransition) 요일을 빼면 비우는 날도
         * 사라져 다음 해제 요일에 더 많이 남는다. 이 입력을 빼면 해제 요일은 더하기만 만든다.
         */
        REMOVE_UNLOCK_DAY,
        /**
         * 휴식 규칙의 적용 범위 넓히기. 새로 들어온 앱을 쓰면 주기가 먼저 시작해 그 뒤의 휴식이 쌓이고,
         * 원래 앱의 사용은 휴식을 채운 순간 함께 지워진다(RestCycleTracker.kt observe). 비교는 범위가
         * 넓어지면 true다(RestrictionComparator.kt:128).
         */
        WIDEN_REST_SCOPE,
        /**
         * 필요한 휴식 늘리기. old가 먼저 휴식을 채워 새 주기를 시작한 뒤에는, 주기를 이어 온 new가 앞의
         * 휴식까지 합쳐 먼저 채운다(RestCycleTracker.kt observe, restAt). 비교는 늘리면 true다
         * (RestrictionComparator.kt:135).
         */
        RAISE_REQUIRED_REST,
        /**
         * 휴식을 세는 시간 줄이기. 원리는 위와 같다. 만든 입력으로는 나오지 않아 [shortenedRestWindowCase]로 확인한다:
         * 사용 13분, 필요한 휴식 5분, 세는 시간 20분을 12분으로 바꾸고 a를 0~1, 4~15, 17~18, 21~33분에 쓰면
         * 33분에 old는 13분을 다 써 막고 new는 12분이라 연다.
         */
        SHORTEN_REST_WINDOW
    }

    private val removedInputs = Removed.entries.toSet()

    // ---- 판정 ----

    private data class Result(
        val sameOrStricter: Boolean,
        val reflexive: Boolean,
        val oldBlocks: Boolean,
        /** old는 막고 new는 여는 앱. */
        val opened: String?,
        /** 실제로 설정을 바꾼 편집의 field. 뺀 입력은 아무것도 바꾸지 않는 편집이 되어 세지 않는다. */
        val fields: Set<Field>
    )

    /** 설정을 만들 수 없으면(저장이 거절되면) null. */
    private fun check(world: World): Result? {
        val old = world.old() ?: return null
        val first = save(old, world.changes, world.editMin, world) ?: return null
        val saved = if (world.later.isEmpty()) first else {
            val second = save(first.live, world.later, world.laterMin, world) ?: return null
            Saved(first.sameOrStricter && second.sameOrStricter, second.live)
        }
        val sessions = world.sessions()
        val overrides = world.overrides()
        fun blocked(snapshot: AppRuleSnapshot, app: String) = !AppRuleEvaluator.evaluate(
            snapshot = snapshot,
            packageName = app,
            useDayId = world.useDayId,
            sessions = sessions,
            nowMs = world.ms(world.nowMin),
            zone = ZONE,
            useDayCalculator = CALCULATOR,
            availablePackages = APPS.toSet(),
            overrides = overrides
        ).isAllowed
        val oldBlocked = APPS.filter { blocked(old, it) }
        return Result(
            sameOrStricter = saved.sameOrStricter,
            reflexive = RestrictionComparator.appRuleSnapshots(old, old) &&
                RestrictionComparator.appRuleSnapshots(saved.live, saved.live),
            oldBlocks = oldBlocked.isNotEmpty(),
            opened = oldBlocked.firstOrNull { !blocked(saved.live, it) },
            fields = buildSet {
                var current = old
                (world.changes + world.later).forEach { change ->
                    val next = change.apply(current).normalized()
                    if (next != current) add(change.field)
                    current = next
                }
            }
        )
    }

    private data class Saved(val sameOrStricter: Boolean, val live: AppRuleSnapshot)

    /** `updateAppRuleSnapshot`과 `updateGated`(utils/DataStore.kt)가 하는 저장 한 번. */
    private fun save(current: AppRuleSnapshot, changes: List<Change>, atMin: Int, world: World): Saved? {
        val edited = changes.fold(current) { snapshot, change -> change.apply(snapshot) }.normalized()
        if (!edited.isValid) return null
        val proposed = GSON.fromJson(GSON.toJson(edited), AppRuleSnapshot::class.java)
        return Saved(
            sameOrStricter = RestrictionComparator.appRuleSnapshots(current, proposed),
            live = applyTimeline(current, proposed, changes.firstNotNullOfOrNull { it.mode }, world.ms(atMin))
        )
    }

    private fun applyTimeline(
        previous: AppRuleSnapshot,
        proposed: AppRuleSnapshot,
        mode: AppGroupEditMode?,
        atMs: Long
    ): AppRuleSnapshot {
        if (mode == null) return proposed
        val before = previous.appGroups.associate { it.id to it.selectedPackages.toSet() }
        val after = proposed.appGroups.associate { it.id to it.selectedPackages.toSet() }
        val changed = (before.keys + after.keys).filter { before[it] != after[it] }
        if (changed.isEmpty()) return proposed
        val effectiveAt = AppGroupMembershipTimeline.effectiveAt(mode, atMs, CALCULATOR)
        return AppGroupMembershipTimeline.apply(previous, proposed, changed.associateWith { effectiveAt })
    }

    // ---- 만든 입력 ----

    private enum class Field(val label: String) {
        ALLOWANCE("사용 가능 시간"),
        ACTIVE("활성 여부"),
        RULE_ADD("규칙 추가"),
        RULE_REMOVE("규칙 삭제"),
        WEEKDAYS("요일"),
        TIME_RANGES("시간대"),
        INCLUDE_ALL("모든 앱 포함"),
        INCLUDED("포함 앱 그룹"),
        EXCLUDED("제외 앱 그룹"),
        GROUP_APPS("앱 그룹 구성"),
        GROUP_ADD("앱 그룹 추가"),
        GROUP_DELETE("앱 그룹 삭제"),
        CONTRIBUTORS("기여 앱 그룹"),
        CONDITION("사용 조건 켜고 끄기"),
        TOTAL_MINUTES("사용 조건 시간"),
        GROUP_MINUTES("그룹별 조건 시간"),
        EARNED("적립 허용량"),
        STALE_ID("없는 그룹 id"),
        GUARDIAN("보호자 추가시간 허용")
    }

    /** 편집 한 가지. [mode]는 앱 그룹 편집 화면에서 고르는 적용 시점이다. */
    private class Change(
        val field: Field,
        val text: String,
        val mode: AppGroupEditMode? = null,
        val apply: (AppRuleSnapshot) -> AppRuleSnapshot
    ) {
        fun at(mode: AppGroupEditMode) = Change(field, text, this.mode?.let { mode }, apply)
    }

    /** 사용일 시작에서 [from]분부터 [until]분까지. null이면 아직 열려 있다. */
    private data class Use(val app: String, val from: Int, val until: Int?)

    private data class Grant(val rule: String, val at: Int, val minutes: Long)

    private data class Skip(val rule: String, val from: Int, val until: Int)

    /** 앞서 저장한 앱 그룹 편집. [created]면 그때 처음 만든 그룹이다. */
    private data class GroupEdit(
        val group: String,
        val apps: List<String>,
        val mode: AppGroupEditMode,
        val at: Int,
        val created: Boolean = false
    )

    private data class World(
        val date: LocalDate,
        val groups: Map<String, List<String>>,
        val history: List<GroupEdit>,
        val rules: List<AppRule>,
        val changes: List<Change>,
        val uses: List<Use>,
        val grants: List<Grant>,
        val skips: List<Skip>,
        val editMin: Int,
        val nowMin: Int,
        /** 둘째 저장. 비어 있으면 한 번만 저장한다. */
        val later: List<Change> = emptyList(),
        val laterMin: Int = editMin
    ) {
        val useDayId: String get() = date.toString()

        fun ms(minute: Int): Long = CALCULATOR.windowFor(useDayId).first + minute * 60_000L

        fun sessions() = uses.mapIndexed { index, use ->
            ForegroundSession(index + 1L, useDayId, use.app, ms(use.from), use.until?.let(::ms))
        }

        fun overrides() = AppRuleOverrideState(
            useDayId,
            0L,
            grants.map { AppRuleGuardianGrant(it.rule, useDayId, ms(it.at), it.minutes * 60_000L) },
            skips.map { AppRuleGuardianSkip(it.rule, useDayId, ms(it.until), ms(it.from)) }
        )
    }

    /** 앞선 앱 그룹 편집까지 저장한 설정. */
    private fun World.old(): AppRuleSnapshot? {
        val created = history.filter { it.created }.map { it.group }.toSet()
        var start = AppRuleSnapshot(
            groups.filterKeys { it !in created }.map { (id, apps) -> AppRuleAppGroup(id, id, apps) },
            rules
        )
        // 오늘 만든 그룹은 만든 저장이 남기는 이력을 갖고 처음부터 목록에 있다. 규칙이 그 그룹을 언제부터
        // 가리켰는지는 저장에 남지 않는다.
        history.filter { it.created }.forEach { edit ->
            val proposed = start.copy(appGroups = start.appGroups + AppRuleAppGroup(edit.group, edit.group, edit.apps))
            start = applyTimeline(start, proposed, edit.mode, ms(edit.at))
        }
        start = start.normalized()
        if (!start.isValid) return null
        return history.filterNot { it.created }.sortedBy { it.at }.fold(start) { current, edit ->
            val proposed = current.copy(
                appGroups = current.appGroups.map {
                    if (it.id == edit.group) it.copy(selectedPackages = edit.apps) else it
                }
            )
            applyTimeline(current, proposed, edit.mode, ms(edit.at))
        }
    }

    private fun generate(
        random: Random,
        focus: List<Field>,
        all: List<Field>,
        earlierEdits: Boolean,
        contributors: Boolean
    ): World {
        val date = FIRST_DATE.plusDays(random.nextLong(7))
        val groups = GROUPS.associateWith { APPS.shuffled(random).take(1 + random.nextInt(2)) }
        val rules = List(1 + random.nextInt(2)) { rule(random, "r${it + 1}", date) }
            .map { if (contributors) withContributors(random, it) else it }
        val boundaries = rules.flatMap { rule ->
            rule.effectiveTimeRanges().flatMap { listOf(offsetOf(it.startMinute), offsetOf(it.endMinute)) }
        }
        fun minute(): Int = when (random.nextInt(4)) {
            0 -> boundaries.random(random)
            1 -> boundaries.random(random) - 1
            else -> random.nextInt(1440)
        }.coerceIn(0, 1439)
        val nowMin = maxOf(1, minute())
        val editMin = if (random.nextBoolean()) nowMin else random.nextInt(nowMin + 1)
        val lengths = rules.flatMap { listOf(it.allowedMinutes.toInt(), it.allowedMinutes.toInt() + 1) } +
            listOf(1, 5, 10, 30, 90)
        val uses = List(random.nextInt(6)) {
            val from = if (random.nextInt(3) == 0) minute() else random.nextInt(nowMin)
            val length = maxOf(1, lengths.random(random))
            val start = minOf(from, nowMin - 1)
            Use(APPS.random(random), start, if (random.nextInt(5) == 0) null else minOf(start + length, nowMin))
        }
        val grants = if (random.nextInt(3) != 0) emptyList() else
            listOf(Grant(rules.random(random).id, random.nextInt(nowMin + 1), listOf(1L, 5L, 30L).random(random)))
        val skips = if (random.nextInt(6) != 0) emptyList() else {
            val from = random.nextInt(nowMin)
            listOf(Skip(rules.random(random).id, from, from + 1 + random.nextInt(120)))
        }
        val history = if (!earlierEdits || Removed.GROUP_CHANGED_TODAY in removedInputs) emptyList() else List(random.nextInt(3)) {
            val group = GROUPS.random(random)
            val apps = if (random.nextBoolean()) groups.getValue(group)
            else APPS.shuffled(random).take(1 + random.nextInt(2))
            GroupEdit(group, apps, mode(random), random.nextInt(editMin + 1), created = random.nextInt(4) == 0)
        }.distinctBy { it.group to it.created }
        val world = World(date, groups, history, rules, emptyList(), uses, grants, skips, editMin, nowMin)
        val old = world.old() ?: return world
        val changes = mutableListOf<Change>()
        changes += change(random, focus.random(random), old)
        val next = changes[0].apply(old)
        if (next.appRules.isNotEmpty() && random.nextInt(3) == 0) {
            changes += change(random, all.random(random), next)
        }
        val forced = Removed.REFERENCE_TO_GROUP_CREATED_NOW in removedInputs &&
            changes.any { it.field == Field.GROUP_ADD }
        // 한 저장의 적용 시점은 하나다. 첫 편집의 것을 쓰므로 그룹을 더하는 편집을 앞에 둔다.
        return world.copy(changes = if (forced) changes.sortedBy { it.field != Field.GROUP_ADD } else changes)
    }

    private fun thenSaveAgain(random: Random, world: World, all: List<Field>): World {
        if (world.changes.isEmpty()) return world
        val old = world.old() ?: return world
        // 같은 앱의 그룹을 새로 만들고 규칙을 옮기는 두 저장은 field를 아무렇게나 고르면 거의 나오지 않는다.
        val copy = if (random.nextInt(8) == 0) copyThenSwitch(random, old) else null
        val changes = copy?.first?.let(::listOf) ?: world.changes
        // 첫 저장이 "지금부터"면 둘째 저장이 보는 설정에는 하루 중간 이력이 있다.
        val first = if (Removed.GROUP_CHANGED_TODAY !in removedInputs) changes
        else changes.map { it.at(AppGroupEditMode.CURRENT_USE_DAY_START) }
        val saved = save(old, first, world.editMin, world) ?: return world.copy(changes = first)
        if (saved.live.appRules.isEmpty()) return world.copy(changes = first)
        return world.copy(
            changes = first,
            later = listOf(copy?.second ?: change(random, all.random(random), saved.live)),
            laterMin = world.editMin + random.nextInt(world.nowMin - world.editMin + 1)
        )
    }

    private fun copyThenSwitch(random: Random, old: AppRuleSnapshot): Pair<Change, Change>? {
        val (rule, from) = old.appRules
            .flatMap { rule -> rule.effectiveScope().includedGroupIds.map { rule.id to it } }
            .randomOrNull(random) ?: return null
        val apps = old.appGroups.firstOrNull { it.id == from }?.selectedPackages ?: return null
        val add = Change(Field.GROUP_ADD, "앱 그룹 g4 = $apps 추가", AppGroupEditMode.NOW) {
            it.copy(appGroups = it.appGroups + AppRuleAppGroup("g4", "g4", apps))
        }
        val switch = scopeChange(Field.INCLUDED, rule, "포함 앱 그룹 $from 를 g4로") {
            it.copy(includedGroupIds = it.includedGroupIds - from + "g4")
        }
        return add to switch
    }

    private fun rule(random: Random, id: String, date: LocalDate): AppRule {
        val today = date.dayOfWeek.value % 7
        val weekdays = if (random.nextInt(4) != 0) (0..6).toSet()
        else (0..6).filter { it == today || random.nextBoolean() }.toSet()
        val ranges = if (random.nextInt(3) != 0) listOf(AppRuleTimeRange(0, 0))
        else List(1 + random.nextInt(2)) { range(random) }
        val includeAll = random.nextInt(4) == 0
        return AppRule(
            id = id,
            name = id,
            isActive = random.nextInt(8) != 0,
            weekdays = weekdays,
            startMinute = ranges.first().startMinute,
            endMinute = ranges.first().endMinute,
            allowedMinutes = ALLOWANCES.random(random),
            scope = AppRuleScope(
                includeAllApps = includeAll,
                includedGroupIds = if (includeAll) emptySet() else GROUPS.shuffled(random).take(1 + random.nextInt(2)).toSet(),
                excludedGroupIds = if (random.nextInt(4) == 0) setOf(GROUPS.random(random)) else emptySet()
            ),
            timeRanges = ranges,
            guardianExtraTimeAllowed = random.nextInt(4) != 0
        )
    }

    private fun withContributors(random: Random, rule: AppRule): AppRule {
        val ids = GROUPS.shuffled(random).take(random.nextInt(3)).toMutableSet()
        val minutes = ids.filter { random.nextBoolean() }.associateWith { listOf(1L, 5L, 10L).random(random) }
        if (random.nextInt(8) == 0) ids += STALE
        return rule.copy(
            contributorGroupIds = ids,
            usageConditionEnabled = random.nextInt(3) == 0,
            usageConditionMinutes = listOf(0L, 1L, 5L, 10L).random(random),
            contributorGroupConditionMinutes = minutes,
            earnedAllowanceEnabled = random.nextInt(3) == 0
        )
    }

    private fun range(random: Random): AppRuleTimeRange {
        fun minute() = if (random.nextBoolean()) random.nextInt(24) * 60 else random.nextInt(1440)
        val start = minute()
        // 끝이 시작보다 이르면 자정을 넘기고, 같으면 하루 전체다.
        return AppRuleTimeRange(start, if (random.nextInt(8) == 0) start else minute())
    }

    private fun change(random: Random, field: Field, old: AppRuleSnapshot): Change {
        val rule = old.appRules.random(random)
        return when (field) {
            Field.CONTRIBUTORS -> {
                val group = GROUPS.random(random)
                // 편집 화면은 고르지 않은 그룹의 조건 시간을 버린다(CreateAppRuleFragment.kt:443).
                // isValid는 남겨 둔 것도 받는다.
                val keepMinutes = random.nextInt(4) == 0 && Removed.LEFTOVER_GROUP_MINUTES !in removedInputs
                val text = "기여 앱 그룹 $group 뒤집기" + if (keepMinutes) " (조건 시간은 남김)" else ""
                ruleChange(field, rule.id, text) {
                    val ids = toggled(it.contributorGroupIds, group)
                    it.copy(
                        contributorGroupIds = ids,
                        contributorGroupConditionMinutes = if (keepMinutes) it.contributorGroupConditionMinutes
                        else it.contributorGroupConditionMinutes.filterKeys(ids::contains)
                    )
                }
            }
            Field.CONDITION -> ruleChange(field, rule.id, "사용 조건 뒤집기") {
                it.copy(usageConditionEnabled = !it.usageConditionEnabled)
            }
            Field.TOTAL_MINUTES -> {
                val minutes = listOf(0L, rule.usageConditionMinutes + 1, rule.usageConditionMinutes - 1, 5L)
                    .random(random).coerceAtLeast(0L)
                ruleChange(field, rule.id, "사용 조건 시간을 ${minutes}분으로") { it.copy(usageConditionMinutes = minutes) }
            }
            Field.GROUP_MINUTES -> {
                val group = rule.contributorGroupIds.randomOrNull(random) ?: GROUPS.random(random)
                val before = rule.contributorGroupConditionMinutes[group] ?: 0L
                val minutes = listOf(0L, before + 1, before - 1).random(random).coerceAtLeast(0L)
                ruleChange(field, rule.id, "$group 조건 시간을 ${minutes}분으로") {
                    if (group !in it.contributorGroupIds) it else it.copy(
                        contributorGroupConditionMinutes = (it.contributorGroupConditionMinutes + (group to minutes))
                            .filterValues { value -> value > 0L }
                    )
                }
            }
            Field.EARNED -> ruleChange(field, rule.id, "적립 허용량 뒤집기") {
                it.copy(earnedAllowanceEnabled = !it.earnedAllowanceEnabled)
            }
            Field.STALE_ID -> {
                // 화면은 없는 id를 새로 넣지도 빼지도 못한다. 그룹을 지우면 생긴다.
                val remove = STALE in rule.contributorGroupIds
                val text = "기여 앱 그룹에서 없는 id를 " + if (remove) "빼기" else "넣기"
                ruleChange(field, rule.id, text) {
                    it.copy(
                        contributorGroupIds = if (!remove) it.contributorGroupIds + STALE
                        else if (Removed.REMOVE_STALE_CONTRIBUTOR in removedInputs) it.contributorGroupIds
                        else it.contributorGroupIds - STALE
                    )
                }
            }
            Field.GUARDIAN -> ruleChange(field, rule.id, "보호자 추가시간 허용 뒤집기") {
                it.copy(guardianExtraTimeAllowed = !it.guardianExtraTimeAllowed)
            }
            Field.INCLUDE_ALL -> {
                val group = GROUPS.random(random)
                scopeChange(field, rule.id, "모든 앱 포함 뒤집기 (끄면 $group 포함)") {
                    it.copy(
                        includeAllApps = !it.includeAllApps,
                        includedGroupIds = if (it.includeAllApps) setOf(group) else emptySet()
                    )
                }
            }
            Field.INCLUDED -> {
                val one = old.appGroups.map { it.id }.shuffled(random).firstOrNull() ?: GROUPS.first()
                val swap = random.nextBoolean()
                val text = if (swap) "포함 앱 그룹을 $one 하나로" else "포함 앱 그룹 $one 뒤집기"
                scopeChange(field, rule.id, text) {
                    it.copy(includedGroupIds = if (swap) setOf(one) else toggled(it.includedGroupIds, one))
                }
            }
            Field.EXCLUDED -> {
                val group = GROUPS.random(random)
                scopeChange(field, rule.id, "제외 앱 그룹 $group 뒤집기") {
                    it.copy(excludedGroupIds = toggled(it.excludedGroupIds, group))
                }
            }
            Field.GROUP_APPS -> {
                var group = old.appGroups.randomOrNull(random) ?: return Change(field, "바꿀 앱 그룹 없음") { it }
                var app = APPS.random(random)
                // 기여 그룹 사이로 앱을 옮기는 편집은 아무 그룹과 앱을 고르면 드물게만 나온다.
                val shared = old.appRules.map { rule -> old.appGroups.filter { it.id in rule.contributorGroupIds } }
                    .filter { it.size > 1 }
                if (shared.isNotEmpty() && random.nextBoolean()) {
                    val (into, from) = shared.random(random).shuffled(random)
                    group = into
                    app = from.selectedPackages.random(random)
                }
                var apps = toggled(group.selectedPackages.toSet(), app).toList()
                    // 편집 화면은 빈 그룹을 저장하지 않는다.
                    .ifEmpty { listOf(APPS.first { it != app }) }
                val added = apps - group.selectedPackages.toSet()
                val sharesIntoCondition = old.appRules.any { other ->
                    group.id in other.contributorGroupIds &&
                        other.contributorGroupConditionMinutes[group.id] != null &&
                        old.appGroups.any { it.id in other.contributorGroupIds && it.selectedPackages.any(added::contains) }
                }
                if (sharesIntoCondition && Removed.SHARE_APP_INTO_CONDITION_GROUP in removedInputs) {
                    apps = group.selectedPackages
                }
                Change(field, "앱 그룹 ${group.id} 를 $apps 로", mode(random)) { snapshot ->
                    snapshot.copy(
                        appGroups = snapshot.appGroups.map {
                            if (it.id == group.id) it.copy(selectedPackages = apps) else it
                        }
                    )
                }
            }
            Field.GROUP_ADD -> {
                val apps = APPS.shuffled(random).take(1 + random.nextInt(2))
                val id = rule.effectiveScope().includedGroupIds.firstOrNull()
                val refer = random.nextBoolean() && id != null
                val text = "앱 그룹 g4 = $apps 추가" + if (refer) ", 규칙 ${rule.id}의 $id 를 g4로" else ""
                val mode = if (refer && Removed.REFERENCE_TO_GROUP_CREATED_NOW in removedInputs) {
                    AppGroupEditMode.CURRENT_USE_DAY_START
                } else mode(random)
                Change(field, text, mode) { snapshot ->
                    snapshot.copy(
                        appGroups = snapshot.appGroups + AppRuleAppGroup("g4", "g4", apps),
                        appRules = snapshot.appRules.map {
                            if (!refer || it.id != rule.id) it else it.copy(
                                scope = it.effectiveScope().copy(
                                    includedGroupIds = it.effectiveScope().includedGroupIds - id!! + "g4"
                                )
                            )
                        }
                    )
                }
            }
            Field.GROUP_DELETE -> {
                val group = old.appGroups.randomOrNull(random)?.id ?: GROUPS.first()
                // 화면의 "참조 빼기"와 "규칙도 삭제"
                val removeReferences = random.nextBoolean()
                val text = "앱 그룹 $group 삭제 (" + if (removeReferences) "참조 빼기)" else "규칙도 삭제)"
                Change(field, text) {
                    it.deleteTargetGroup(group, removeReferences, !removeReferences) ?: it
                }
            }
            Field.ALLOWANCE -> {
                val minutes = listOf(
                    rule.allowedMinutes - 1,
                    rule.allowedMinutes + 1,
                    ALLOWANCES.random(random)
                ).random(random).coerceAtLeast(0L)
                ruleChange(field, rule.id, "사용 가능 시간을 ${minutes}분으로") { it.copy(allowedMinutes = minutes) }
            }
            Field.ACTIVE ->
                ruleChange(field, rule.id, "활성 여부 뒤집기") { it.copy(isActive = !it.isActive) }
            Field.RULE_ADD -> {
                val added = rule(random, "new", FIRST_DATE)
                Change(field, "규칙 추가 $added") { it.copy(appRules = it.appRules + added) }
            }
            Field.RULE_REMOVE -> Change(field, "규칙 ${rule.id} 삭제") { snapshot ->
                snapshot.copy(appRules = snapshot.appRules.filterNot { it.id == rule.id })
            }
            Field.WEEKDAYS -> {
                val day = random.nextInt(7)
                ruleChange(field, rule.id, "요일 $day 뒤집기 (0=일요일)") {
                    it.copy(weekdays = if (day in it.weekdays) it.weekdays - day else it.weekdays + day)
                }
            }
            Field.TIME_RANGES -> {
                val current = rule.effectiveTimeRanges()
                val index = random.nextInt(current.size)
                val old = current[index]
                fun moved(minute: Int) = (minute + listOf(-60, -1, 1, 60).random(random)).coerceIn(0, 1439)
                val next = when (random.nextInt(6)) {
                    0 -> current + range(random)
                    1 -> if (current.size > 1) current - old else listOf(range(random))
                    2 -> current.toMutableList().apply { set(index, old.copy(startMinute = moved(old.startMinute))) }
                    3 -> current.toMutableList().apply { set(index, old.copy(endMinute = moved(old.endMinute))) }
                    // 화면의 time picker는 만들지 않지만 isValid가 받는 24:00 끝
                    4 -> current.toMutableList().apply { set(index, old.copy(endMinute = 1440)) }
                    else -> current.toMutableList().apply { set(index, range(random)) }
                }
                ruleChange(field, rule.id, "시간대를 $next 로") {
                    it.copy(timeRanges = next, startMinute = next.first().startMinute, endMinute = next.first().endMinute)
                }
            }
        }
    }

    private fun mode(random: Random) = AppGroupEditMode.entries.random(random)

    private fun scopeChange(field: Field, id: String, text: String, edit: (AppRuleScope) -> AppRuleScope) =
        ruleChange(field, id, text) { it.copy(scope = edit(it.effectiveScope()), appGroupId = "") }

    private fun toggled(ids: Set<String>, id: String) = if (id in ids) ids - id else ids + id

    private fun ruleChange(field: Field, id: String, text: String, edit: (AppRule) -> AppRule) =
        Change(field, "규칙 $id: $text") { snapshot ->
            snapshot.copy(appRules = snapshot.appRules.map { if (it.id == id) edit(it) else it })
        }

    // ---- 반례 줄이기 ----

    private fun shrunk(seed: Long, found: World): String {
        fun opens(world: World) = check(world)?.let { it.sameOrStricter && it.opened != null } == true
        var world = found
        while (true) {
            world = smaller(world).firstOrNull(::opens) ?: break
        }
        return "seed $seed: 바로 적용되는 변경이 ${check(world)?.opened} 앱을 연다\n${describe(world)}"
    }

    private fun smaller(world: World): Sequence<World> = sequence {
        fun <T> List<T>.without(index: Int) = filterIndexed { i, _ -> i != index }
        world.changes.indices.forEach { if (world.changes.size > 1) yield(world.copy(changes = world.changes.without(it))) }
        if (world.later.size > 1) world.later.indices.forEach { yield(world.copy(later = world.later.without(it))) }
        world.history.indices.forEach { yield(world.copy(history = world.history.without(it))) }
        world.uses.indices.forEach { yield(world.copy(uses = world.uses.without(it))) }
        world.grants.indices.forEach { yield(world.copy(grants = world.grants.without(it))) }
        world.skips.indices.forEach { yield(world.copy(skips = world.skips.without(it))) }
        world.rules.indices.forEach { yield(world.copy(rules = world.rules.without(it))) }
        world.groups.forEach { (id, apps) ->
            yield(world.copy(groups = world.groups - id))
            apps.forEach { app -> if (apps.size > 1) yield(world.copy(groups = world.groups + (id to apps - app))) }
        }
        world.history.forEachIndexed { index, edit ->
            edit.apps.forEach { app ->
                if (edit.apps.size > 1) {
                    yield(world.copy(history = world.history.toMutableList().apply { set(index, edit.copy(apps = edit.apps - app)) }))
                }
            }
        }
        world.rules.forEachIndexed { index, rule ->
            simpler(rule).forEach { yield(world.copy(rules = world.rules.toMutableList().apply { set(index, it) })) }
        }
    }

    private fun simpler(rule: AppRule): List<AppRule> = listOf(
        rule.copy(weekdays = (0..6).toSet()),
        rule.copy(timeRanges = listOf(AppRuleTimeRange(0, 0)), startMinute = 0, endMinute = 0),
        rule.copy(scope = rule.scope.copy(excludedGroupIds = emptySet())),
        rule.copy(guardianExtraTimeAllowed = false),
        rule.copy(earnedAllowanceEnabled = false),
        rule.copy(usageConditionEnabled = false),
        rule.copy(usageConditionMinutes = 0L),
        rule.copy(contributorGroupConditionMinutes = emptyMap()),
        rule.copy(contributorGroupIds = emptySet(), contributorGroupConditionMinutes = emptyMap())
    ).filter { it != rule }

    private fun describe(world: World): String = buildString {
        fun at(minute: Int) = java.time.Instant.ofEpochMilli(world.ms(minute)).atZone(ZONE).toLocalTime().toString()
        appendLine("날짜 ${world.date} (${world.date.dayOfWeek}), 지금 ${at(world.nowMin)}, 저장 시각 ${at(world.editMin)}")
        world.groups.forEach { (id, apps) -> appendLine("앱 그룹 $id = $apps") }
        world.history.sortedBy { it.at }.forEach {
            appendLine("앞선 저장 ${at(it.at)}: ${it.group} = ${it.apps}${if (it.created) " 새로 만듦" else ""} (${it.mode})")
        }
        world.rules.forEach { appendLine("old $it") }
        world.uses.forEach { appendLine("사용 ${it.app} ${at(it.from)} ~ ${it.until?.let(::at) ?: "지금"}") }
        world.grants.forEach { appendLine("보호자 추가시간 ${it.rule} ${it.minutes}분 (${at(it.at)})") }
        world.skips.forEach { appendLine("건너뛰기 ${it.rule} ${at(it.from)} ~ ${at(it.until)}") }
        fun line(change: Change) = change.text + (change.mode?.let { mode -> " ($mode)" } ?: "")
        world.changes.forEach { appendLine("변경 ${line(it)}") }
        world.later.forEach { appendLine("그다음 저장 ${at(world.laterMin)}: ${line(it)}") }
    }

    private companion object {
        const val SEEDS = 20_000L
        val APPS = listOf("a", "b", "c", "d")
        val GROUPS = listOf("g1", "g2", "g3")
        const val STALE = "deleted"
        val ALLOWANCES = listOf(0L, 1L, 5L, 10L, 30L)
        /** DST가 없는 zone. 규칙의 지역 시각과 경과 시간이 어긋나지 않는다. */
        val ZONE: ZoneId = ZoneId.of("Asia/Seoul")
        val RESET = UseDayResetTime(4, 0)
        val CALCULATOR = ConfigurableUseDayCalculator(ZONE, RESET)
        val FIRST_DATE: LocalDate = LocalDate.of(2026, 12, 20)
        val GSON = Gson()

        fun offsetOf(minuteOfDay: Int): Int = Math.floorMod(minuteOfDay - RESET.minutesSinceMidnight, 1440)
    }
}
