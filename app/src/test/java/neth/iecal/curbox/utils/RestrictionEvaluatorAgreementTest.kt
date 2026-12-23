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
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.domain.apprules.AppGroupMembershipTimeline
import neth.iecal.curbox.domain.apprules.AppRuleEvaluator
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

    private fun runSlice(focus: List<Field>, all: List<Field>) {
        val kept = focus.associateWith { 0 }.toMutableMap()
        val caught = focus.associateWith { 0 }.toMutableMap()
        for (seed in 1L..SEEDS) {
            val world = generate(Random(seed), focus, all)
            val result = check(world) ?: continue
            assertTrue("seed $seed, 약속 2", result.reflexive)
            if (result.opened != null && result.sameOrStricter) throw AssertionError(shrunk(seed, world))
            if (!result.oldBlocks) continue
            world.changes.map { it.field }.distinct().filter { it in kept }.forEach { field ->
                if (result.sameOrStricter) kept[field] = kept.getValue(field) + 1
                else if (result.opened != null) caught[field] = caught.getValue(field) + 1
            }
        }
        println("비교 true이고 old가 막은 수: $kept")
        println("비교 false이고 old는 막고 new는 연 수: $caught")
        assertEquals("만들지 못한 field", emptySet<Field>(), kept.filterValues { it == 0 }.keys)
    }

    // ---- 판정 ----

    private data class Result(
        val sameOrStricter: Boolean,
        val reflexive: Boolean,
        val oldBlocks: Boolean,
        /** old는 막고 new는 여는 앱. */
        val opened: String?
    )

    /** 설정을 만들 수 없으면(저장이 거절되면) null. */
    private fun check(world: World): Result? {
        val old = world.old() ?: return null
        val saved = save(old, world.changes, world.editMin, world) ?: return null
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
            opened = oldBlocked.firstOrNull { !blocked(saved.live, it) }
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
        TIME_RANGES("시간대")
    }

    /** 편집 한 가지. [mode]는 앱 그룹 편집 화면에서 고르는 적용 시점이다. */
    private class Change(
        val field: Field,
        val text: String,
        val mode: AppGroupEditMode? = null,
        val apply: (AppRuleSnapshot) -> AppRuleSnapshot
    )

    /** 사용일 시작에서 [from]분부터 [until]분까지. null이면 아직 열려 있다. */
    private data class Use(val app: String, val from: Int, val until: Int?)

    private data class Grant(val rule: String, val at: Int, val minutes: Long)

    private data class Skip(val rule: String, val from: Int, val until: Int)

    private data class GroupEdit(val group: String, val apps: List<String>, val mode: AppGroupEditMode, val at: Int)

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
        val nowMin: Int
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
        val start = AppRuleSnapshot(groups.map { (id, apps) -> AppRuleAppGroup(id, id, apps) }, rules).normalized()
        if (!start.isValid) return null
        return history.sortedBy { it.at }.fold(start) { current, edit ->
            val proposed = current.copy(
                appGroups = current.appGroups.map {
                    if (it.id == edit.group) it.copy(selectedPackages = edit.apps) else it
                }
            )
            applyTimeline(current, proposed, edit.mode, ms(edit.at))
        }
    }

    private fun generate(random: Random, focus: List<Field>, all: List<Field>): World {
        val date = FIRST_DATE.plusDays(random.nextLong(7))
        val groups = GROUPS.associateWith { APPS.shuffled(random).take(1 + random.nextInt(2)) }
        val rules = List(1 + random.nextInt(2)) { rule(random, "r${it + 1}", date) }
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
        val world = World(date, groups, emptyList(), rules, emptyList(), uses, grants, skips, editMin, nowMin)
        val old = world.old() ?: return world
        val changes = mutableListOf<Change>()
        changes += change(random, focus.random(random), old)
        val next = changes[0].apply(old)
        if (next.appRules.isNotEmpty() && random.nextInt(3) == 0) {
            changes += change(random, all.random(random), next)
        }
        return world.copy(changes = changes)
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

    private fun range(random: Random): AppRuleTimeRange {
        fun minute() = if (random.nextBoolean()) random.nextInt(24) * 60 else random.nextInt(1440)
        val start = minute()
        // 끝이 시작보다 이르면 자정을 넘기고, 같으면 하루 전체다.
        return AppRuleTimeRange(start, if (random.nextInt(8) == 0) start else minute())
    }

    private fun change(random: Random, field: Field, old: AppRuleSnapshot): Change {
        val rule = old.appRules.random(random)
        return when (field) {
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
        world.history.indices.forEach { yield(world.copy(history = world.history.without(it))) }
        world.uses.indices.forEach { yield(world.copy(uses = world.uses.without(it))) }
        world.grants.indices.forEach { yield(world.copy(grants = world.grants.without(it))) }
        world.skips.indices.forEach { yield(world.copy(skips = world.skips.without(it))) }
        world.rules.indices.forEach { yield(world.copy(rules = world.rules.without(it))) }
        world.groups.forEach { (id, apps) ->
            yield(world.copy(groups = world.groups - id))
            apps.forEach { app -> if (apps.size > 1) yield(world.copy(groups = world.groups + (id to apps - app))) }
        }
        world.rules.forEachIndexed { index, rule ->
            simpler(rule).forEach { yield(world.copy(rules = world.rules.toMutableList().apply { set(index, it) })) }
        }
    }

    private fun simpler(rule: AppRule): List<AppRule> = listOf(
        rule.copy(weekdays = (0..6).toSet()),
        rule.copy(timeRanges = listOf(AppRuleTimeRange(0, 0)), startMinute = 0, endMinute = 0),
        rule.copy(scope = rule.scope.copy(excludedGroupIds = emptySet())),
        rule.copy(guardianExtraTimeAllowed = false)
    ).filter { it != rule }

    private fun describe(world: World): String = buildString {
        fun at(minute: Int) = java.time.Instant.ofEpochMilli(world.ms(minute)).atZone(ZONE).toLocalTime().toString()
        appendLine("날짜 ${world.date} (${world.date.dayOfWeek}), 지금 ${at(world.nowMin)}, 저장 시각 ${at(world.editMin)}")
        world.groups.forEach { (id, apps) -> appendLine("앱 그룹 $id = $apps") }
        world.history.sortedBy { it.at }.forEach { appendLine("앞선 저장 ${at(it.at)}: ${it.group} = ${it.apps} (${it.mode})") }
        world.rules.forEach { appendLine("old $it") }
        world.uses.forEach { appendLine("사용 ${it.app} ${at(it.from)} ~ ${it.until?.let(::at) ?: "지금"}") }
        world.grants.forEach { appendLine("보호자 추가시간 ${it.rule} ${it.minutes}분 (${at(it.at)})") }
        world.skips.forEach { appendLine("건너뛰기 ${it.rule} ${at(it.from)} ~ ${at(it.until)}") }
        world.changes.forEach { appendLine("변경 ${it.text}" + (it.mode?.let { mode -> " ($mode)" } ?: "")) }
    }

    private companion object {
        const val SEEDS = 20_000L
        val APPS = listOf("a", "b", "c", "d")
        val GROUPS = listOf("g1", "g2", "g3")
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
