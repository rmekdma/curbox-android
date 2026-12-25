package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.utils.UseDay
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import kotlin.random.Random

/**
 * For a rule whose window covers the whole use day, settlement must find the same unused guardian
 * time that the live decision reports at the last instant of that day.
 */
class SettlementMatchesLiveEvaluationTest {

    private val zone = ZoneId.of("UTC")
    private val day = "2026-08-17"
    private val window = UseDay.windowFor(day, zone, UseDayResetTime())

    @Test
    fun settlementMatchesTheLastLiveDecisionOfTheUseDay() {
        var unmetWithSpentExtra = 0
        var historyChangedTheCondition = 0
        var partlySpent = 0
        var skipped = 0

        repeat(CASES) { seed ->
            val random = Random(seed)
            val case = generate(random)
            val live = lastLiveDecision(case, case.snapshot)

            val settled = AppRuleEvaluator.computeUnusedGuardianMinutes(
                rule = case.rule,
                snapshot = case.snapshot,
                useDayId = day,
                sessions = case.sessions,
                overrides = case.overrides,
                zone = zone
            )

            assertEquals("seed $seed", live.guardianRemainingMillis / MINUTE, settled)

            if (!live.isConditionMet && live.guardianUsedMillis > 0L) unmetWithSpentExtra++
            if (live.isConditionMet != lastLiveDecision(case, withoutHistory(case.snapshot)).isConditionMet) {
                historyChangedTheCondition++
            }
            if (live.guardianUsedMillis > 0L && live.guardianRemainingMillis > 0L) partlySpent++
            if (live.skippedUsageMillis > 0L) skipped++
        }

        // Equal results prove little unless the cases that can differ were generated.
        assertTrue("$unmetWithSpentExtra", unmetWithSpentExtra > 20)
        assertTrue("$historyChangedTheCondition", historyChangedTheCondition > 20)
        assertTrue("$partlySpent", partlySpent > 20)
        assertTrue("$skipped", skipped > 20)
    }

    private class Case(
        val rule: AppRule,
        val snapshot: AppRuleSnapshot,
        val sessions: List<ForegroundSession>,
        val overrides: AppRuleOverrideState
    )

    private fun lastLiveDecision(case: Case, snapshot: AppRuleSnapshot): AppRuleEvaluation =
        AppRuleEvaluator.evaluateRuleForSnapshot(
            snapshot = snapshot,
            rule = case.rule,
            useDayId = day,
            sessions = case.sessions,
            nowMs = window.last,
            zone = zone,
            overrides = case.overrides
        )

    private fun withoutHistory(snapshot: AppRuleSnapshot) = snapshot.copy(
        appGroups = snapshot.appGroups.map { it.copy(membershipHistory = emptyList()) }
    )

    private fun generate(random: Random): Case {
        val target = AppRuleAppGroup.create("Games", listOf("game"))
        val math = AppRuleAppGroup.create("Math", listOf("math", "shared"))
        val reading = AppRuleAppGroup.create("Reading", listOf("book", "shared"))
        val before = listOf(target, math, reading)
        // Some groups get a different set of apps partway through the day.
        val changed = before.filter { random.nextInt(3) == 0 }.associate { group ->
            group.id to APPS.filter { random.nextBoolean() }.ifEmpty { listOf("game") }
        }
        val rule = AppRule(
            id = "rule",
            name = "rule",
            weekdays = (0..6).toSet(),
            startMinute = 0,
            endMinute = 0,
            appGroupId = target.id,
            allowedMinutes = random.nextLong(0, 30),
            usageConditionEnabled = random.nextBoolean(),
            usageConditionMinutes = random.nextLong(0, 30),
            earnedAllowanceEnabled = random.nextBoolean(),
            contributorGroupIds = setOf(math.id, reading.id),
            contributorGroupConditionMinutes = listOf(math.id, reading.id)
                .filter { random.nextBoolean() }
                .associateWith { random.nextLong(1, 20) },
            rolloverEnabled = true
        )
        val snapshot = AppGroupMembershipTimeline.apply(
            previous = AppRuleSnapshot(before, listOf(rule)),
            proposed = AppRuleSnapshot(
                before.map { group ->
                    changed[group.id]?.let { group.copy(selectedPackages = it) } ?: group
                },
                listOf(rule)
            ),
            effectiveAtByGroup = changed.keys.associateWith { instant(random) }
        )
        val sessions = List(random.nextInt(1, 10)) {
            val start = instant(random)
            ForegroundSession(
                useDayId = day,
                packageName = APPS.random(random),
                startedAtMs = start,
                endedAtMs = minOf(start + random.nextLong(1, 40 * MINUTE), window.last)
            )
        }
        val overrides = AppRuleOverrideState(
            useDayId = day,
            grants = List(random.nextInt(1, 4)) {
                AppRuleGuardianGrant(rule.id, day, instant(random), random.nextLong(1, 40) * MINUTE)
            },
            skips = List(random.nextInt(0, 3)) {
                val from = instant(random)
                AppRuleGuardianSkip(rule.id, day, from + random.nextLong(1, 120 * MINUTE), from)
            }
        )
        return Case(rule, snapshot, sessions, overrides)
    }

    /** Sessions, grants and edits fall in a few hours so that they overlap often. */
    private fun instant(random: Random): Long = window.first + random.nextLong(0, 240 * MINUTE)

    private companion object {
        const val CASES = 1_000
        const val MINUTE = 60_000L
        val APPS = listOf("game", "math", "book", "shared")
    }
}
