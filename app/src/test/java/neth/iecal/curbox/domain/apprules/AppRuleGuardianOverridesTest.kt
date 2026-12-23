package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AppRuleGuardianOverridesTest {
    private val zone = ZoneId.of("UTC")
    private val group = AppRuleAppGroup("group", "Reader", listOf("com.example.reader"))
    private val rule = AppRule(
        id = "rule",
        name = "Reader",
        weekdays = setOf(1),
        startMinute = 9 * 60,
        endMinute = 17 * 60,
        appGroupId = group.id,
        allowedMinutes = 0
    )
    private val now = Instant.parse("2026-08-17T10:30:00Z").toEpochMilli()

    @Test
    fun guardianGrantAllowsAZeroAllowanceRuleForTheGrantedMinutes() {
        val state = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 10 * MINUTE,
            now
        )
        val result = evaluate(state)

        assertTrue(result.isAllowed)
        assertEquals(10 * MINUTE, result.evaluations.single().allowanceMillis)
        assertEquals(10 * MINUTE, result.evaluations.single().guardianRemainingMillis)
    }

    @Test
    fun guardianGrantIsConsumedOnlyByTargetForegroundTimeAfterItWasIssued() {
        val state = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 10 * MINUTE,
            now - 5 * MINUTE
        )
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule)),
            "com.example.reader",
            "2026-08-17",
            listOf(
                session(now - 20 * MINUTE, now - 5 * MINUTE),
                session(now - 5 * MINUTE, now)
            ),
            now,
            zone,
            overrides = state
        )

        assertTrue(result.isAllowed)
        assertEquals(5 * MINUTE, result.evaluations.single().guardianUsedMillis)
        assertEquals(5 * MINUTE, result.evaluations.single().guardianRemainingMillis)
    }

    @Test
    fun aFutureDatedGrantCannotPreAuthorizeCurrentForeground() {
        val state = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 10 * MINUTE,
            now + MINUTE
        )
        val result = evaluate(state)

        assertFalse(result.isAllowed)
        assertEquals(0L, result.evaluations.single().guardianAllowanceMillis)
    }

    @Test
    fun skipMakesOnlyTheSelectedRuleAllowedAndDoesNotHideAnotherDenial() {
        val skipped = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"),
            "rule",
            "2026-08-17",
            now + 20 * MINUTE,
            now + 60 * MINUTE,
            now
        )
        val other = rule.copy(id = "other", allowedMinutes = 0)
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule, other)),
            "com.example.reader",
            "2026-08-17",
            emptyList(),
            now,
            zone,
            overrides = skipped
        )

        assertFalse(result.isAllowed)
        assertEquals(listOf("other"), result.denyingRules.map { it.ruleId })
        assertTrue(result.evaluations.first { it.ruleId == "rule" }.isSkipped)
        assertEquals(0L, result.evaluations.first { it.ruleId == "rule" }.usedMillis)
    }

    @Test
    fun approvalsFromAnOlderUseDayAreIgnored() {
        val old = AppRuleOverrideState("2026-08-16").copy(
            grants = listOf(
                neth.iecal.curbox.data.models.AppRuleGuardianGrant(
                    "rule", "2026-08-16", now - MINUTE, 60 * MINUTE
                )
            )
        )
        val result = evaluate(old)

        assertFalse(result.isAllowed)
        assertEquals(0L, result.evaluations.single().guardianAllowanceMillis)
    }

    @Test
    fun guardianGrantBypassesAnUnmetConditionWithoutEnablingEarnedAllowance() {
        val conditional = rule.copy(
            usageConditionEnabled = true,
            usageConditionMinutes = 30
        )
        val state = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 5 * MINUTE, now
        )
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(conditional)),
            "com.example.reader", "2026-08-17", emptyList(), now, zone,
            overrides = state
        )

        assertTrue(result.isAllowed)
        assertEquals(0L, result.evaluations.single().earnedAllowanceMillis)
        assertEquals(5 * MINUTE, result.evaluations.single().guardianAllowanceMillis)
    }

    @Test
    fun skipIsCappedAtTheNextUseDayReset() {
        val reset = now + 60 * MINUTE
        val state = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17",
            selectedUntilMs = reset + 10 * MINUTE,
            nextResetAtMs = reset,
            nowMs = now
        )

        assertEquals(reset, state.skips.single().skipUntilMs)
    }

    @Test
    fun multipleSkipIntervalsRemainDurableAndDoNotReplaceEarlierApproval() {
        val reset = now + 60 * MINUTE
        val first = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17",
            selectedUntilMs = now + 5 * MINUTE,
            nextResetAtMs = reset,
            nowMs = now
        )
        val second = AppRuleGuardianOverrides.skipUntil(
            first, "rule", "2026-08-17",
            selectedUntilMs = now + 15 * MINUTE,
            nextResetAtMs = reset,
            nowMs = now + 10 * MINUTE
        )

        assertEquals(2, second.skips.size)
        assertFalse(AppRuleGuardianOverrides.isSkipped(second, "rule", "2026-08-17", now + 7 * MINUTE))
        assertTrue(AppRuleGuardianOverrides.isSkipped(second, "rule", "2026-08-17", now + 12 * MINUTE))
    }

    @Test
    fun usageDuringAnExpiredSkipIntervalStaysExcludedFromThatRule() {
        val state = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17",
            selectedUntilMs = now + 5 * MINUTE,
            nextResetAtMs = now + 60 * MINUTE,
            nowMs = now
        )
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule.copy(allowedMinutes = 60))),
            "com.example.reader", "2026-08-17",
            listOf(session(now, now + 10 * MINUTE)),
            now + 10 * MINUTE,
            zone,
            overrides = state
        )

        assertEquals(5 * MINUTE, result.evaluations.single().usedMillis)
    }

    @Test
    fun compactionMergesExpiredSkipHistoryWithoutDroppingItsExclusion() {
        val first = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"),
            "rule",
            "2026-08-17",
            selectedUntilMs = now - 10 * MINUTE,
            nextResetAtMs = now + 60 * MINUTE,
            nowMs = now - 20 * MINUTE
        )
        val second = AppRuleGuardianOverrides.skipUntil(
            first,
            "rule",
            "2026-08-17",
            selectedUntilMs = now + 5 * MINUTE,
            nextResetAtMs = now + 60 * MINUTE,
            nowMs = now - 10 * MINUTE
        )

        val compacted = AppRuleGuardianOverrides.compact(
            Settings(appRuleOverrideState = second),
            "2026-08-17"
        )

        assertEquals(1, compacted.skips.size)
        assertEquals(now - 20 * MINUTE, compacted.skips.single().skipFromMs)
        assertEquals(now + 5 * MINUTE, compacted.skips.single().skipUntilMs)
    }

    @Test
    fun compactionKeepsAPastDayOnlyWhileItsSettlementIsPending() {
        fun rolloverRule(id: String) = AppRule(id = id, rolloverEnabled = true)
        val rules = listOf(
            rolloverRule("unsettled"),
            rolloverRule("paused").copy(isActive = false),
            rolloverRule("settled"),
            rolloverRule("no-pool"),
            rolloverRule("no-extra-time").copy(guardianExtraTimeAllowed = false),
            AppRule(id = "no-rollover")
        )
        val pools = rules.filter { it.id != "no-pool" }.associate { rule ->
            val day = if (rule.id == "settled") "2026-08-17" else "2026-08-16"
            rule.id to RuleRolloverPool(rule.id, 0L, day)
        }
        val grants = rules.flatMap { rule ->
            listOf("2026-08-16", "2026-08-17").map { AppRuleGuardianGrant(rule.id, it, 0L, MINUTE) }
        }
        val skips = rules.flatMap { rule ->
            listOf("2026-08-16", "2026-08-17").map { AppRuleGuardianSkip(rule.id, it, 2L, 1L) }
        }

        val compacted = AppRuleGuardianOverrides.compact(
            Settings(
                appRuleSnapshot = AppRuleSnapshot(appRules = rules),
                appRuleRolloverState = AppRuleRolloverState(pools),
                appRuleOverrideState = AppRuleOverrideState("2026-08-16", grants, skips)
            ),
            "2026-08-17"
        )

        val kept = setOf("unsettled", "paused")
        fun survives(ruleId: String, day: String) = day == "2026-08-17" || ruleId in kept
        assertEquals("2026-08-17", compacted.useDayId)
        assertEquals(grants.filter { survives(it.ruleId, it.useDayId) }, compacted.grants)
        assertEquals(
            skips.filter { survives(it.ruleId, it.useDayId) }.toSet(),
            compacted.skips.toSet()
        )
    }

    @Test
    fun approvalsAfterCompactionLeaveTheUnsettledDayAsItWas() {
        val dayStart = now - 60 * MINUTE
        val yesterdaySkip = AppRuleGuardianSkip("rule", "2026-08-16", dayStart, dayStart - MINUTE)
        val yesterdayGrant = AppRuleGuardianGrant("rule", "2026-08-16", dayStart - MINUTE, MINUTE)
        val compacted = AppRuleGuardianOverrides.compact(
            unsettledSettings(
                AppRuleOverrideState("2026-08-16", listOf(yesterdayGrant), listOf(yesterdaySkip))
            ),
            "2026-08-17"
        )
        val granted = AppRuleGuardianOverrides.grant(
            compacted, "rule", "2026-08-17", 5 * MINUTE, now
        )
        val skipped = AppRuleGuardianOverrides.skipUntil(
            granted, "rule", "2026-08-17",
            selectedUntilMs = now + 5 * MINUTE,
            nextResetAtMs = now + 60 * MINUTE,
            nowMs = dayStart
        )

        // The two skips touch at the day start, and merging them would move today's into yesterday.
        val recompacted = AppRuleGuardianOverrides.compact(unsettledSettings(skipped), "2026-08-17")

        assertEquals(yesterdayGrant, recompacted.grants.first())
        assertEquals(
            listOf("2026-08-16" to dayStart, "2026-08-17" to now + 5 * MINUTE),
            recompacted.skips.map { it.useDayId to it.skipUntilMs }
        )
    }

    @Test
    fun yesterdaysRecordsDoNotChangeTodaysDecisionOrGrantedTotal() {
        val today = AppRuleOverrideState(
            "2026-08-17",
            listOf(AppRuleGuardianGrant("rule", "2026-08-17", now - 10 * MINUTE, 10 * MINUTE)),
            emptyList()
        )
        val withYesterday = today.copy(
            grants = listOf(
                AppRuleGuardianGrant("rule", "2026-08-16", now - 20 * MINUTE, 30 * MINUTE)
            ) + today.grants,
            skips = listOf(
                AppRuleGuardianSkip("rule", "2026-08-16", now + 60 * MINUTE, now - 20 * MINUTE)
            )
        )
        val sessions = listOf(session(now - 8 * MINUTE, now - 2 * MINUTE))
        fun decision(state: AppRuleOverrideState) = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule)),
            "com.example.reader", "2026-08-17", sessions, now, zone, overrides = state
        )

        assertEquals(4 * MINUTE, decision(withYesterday).evaluations.single().guardianRemainingMillis)
        assertEquals(decision(today), decision(withYesterday))
        assertEquals(
            10 * MINUTE,
            AppRuleGuardianOverrides.grantMillisForRule(withYesterday, "rule", "2026-08-17", now)
        )
    }

    private fun unsettledSettings(overrides: AppRuleOverrideState) = Settings(
        appRuleSnapshot = AppRuleSnapshot(appRules = listOf(AppRule(id = "rule", rolloverEnabled = true))),
        appRuleRolloverState = AppRuleRolloverState(
            mapOf("rule" to RuleRolloverPool("rule", 0L, "2026-08-16"))
        ),
        appRuleOverrideState = overrides
    )

    @Test
    fun zeroAllowanceStillExposesTheNextSkipBoundaryForRecheck() {
        val until = now + 15 * MINUTE
        val state = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17",
            selectedUntilMs = until,
            nextResetAtMs = now + 60 * MINUTE,
            nowMs = now
        )

        assertEquals(
            until,
            AppRuleGuardianOverrides.nextSkipBoundaryMs(state, "2026-08-17", now)
        )
    }

    @Test
    fun missingContributorCannotBeOpenedByGuardianGrantOrSkip() {
        val grant = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 10 * MINUTE, now
        )
        val grantResult = AppRuleEvaluator.evaluateRule(
            rule = rule,
            targetPackages = setOf("com.example.reader"),
            useDayId = "2026-08-17",
            sessions = emptyList(),
            nowMs = now,
            zone = zone,
            missingContributorGroupIds = setOf("missing"),
            overrides = grant
        )
        val skip = AppRuleGuardianOverrides.skipUntil(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17",
            now + 15 * MINUTE, now + 60 * MINUTE, now
        )
        val skipResult = AppRuleEvaluator.evaluateRule(
            rule = rule,
            targetPackages = setOf("com.example.reader"),
            useDayId = "2026-08-17",
            sessions = emptyList(),
            nowMs = now,
            zone = zone,
            missingContributorGroupIds = setOf("missing"),
            overrides = skip
        )

        assertFalse(grantResult.isAllowed)
        assertFalse(skipResult.isAllowed)
    }

    @Test
    fun resetGenerationInvalidatesSameUseDayApprovals() {
        val state = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(
                useDayId = "2026-08-17",
                useDayGenerationStartedAtMs = 1L
            ),
            "rule", "2026-08-17", 10 * MINUTE, now,
            useDayGenerationStartedAtMs = 1L
        )
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule)),
            "com.example.reader", "2026-08-17", emptyList(), now, zone,
            useDayGenerationStartedAtMs = 2L,
            overrides = state
        )

        assertEquals(0L, result.evaluations.single().guardianAllowanceMillis)
        assertFalse(result.isAllowed)
    }

    @Test
    fun inactiveWindowDoesNotSpendAProactiveGrant() {
        val state = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 10 * MINUTE,
            now - 2 * 60 * MINUTE
        )
        val outsideWindow = now + 8 * 60 * MINUTE
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule)),
            "com.example.reader", "2026-08-17", emptyList(), outsideWindow, zone,
            overrides = state
        )

        assertTrue(result.evaluations.single().isActive.not())
        assertEquals(10 * MINUTE, result.evaluations.single().guardianRemainingMillis)
    }

    @Test
    fun twoRulesKeepIndependentGuardianPoolsForTheSameVisibleMinute() {
        val second = rule.copy(id = "second")
        val state = AppRuleGuardianOverrides.grant(
            AppRuleGuardianOverrides.grant(
                AppRuleOverrideState("2026-08-17"), "rule", "2026-08-17", 5 * MINUTE, now
            ),
            "second", "2026-08-17", 5 * MINUTE, now
        )
        val result = AppRuleEvaluator.evaluate(
            AppRuleSnapshot(listOf(group), listOf(rule, second)),
            "com.example.reader", "2026-08-17", emptyList(), now, zone,
            overrides = state
        )

        assertTrue(result.isAllowed)
        assertEquals(listOf(5 * MINUTE, 5 * MINUTE), result.evaluations.map { it.guardianRemainingMillis })
    }

    @Test
    fun grantMillisForRuleCanExcludeAccumulatedGrants() {
        val useDayId = "2026-08-17"
        val regularGrant = AppRuleGuardianGrant("rule", useDayId, now - 1000L, 10 * MINUTE, isFromAccumulatedPool = false)
        val accumulatedGrant = AppRuleGuardianGrant("rule", useDayId, now - 500L, 25 * MINUTE, isFromAccumulatedPool = true)
        val state = AppRuleOverrideState(useDayId = useDayId, grants = listOf(regularGrant, accumulatedGrant))

        val totalWithAccumulated = AppRuleGuardianOverrides.grantMillisForRule(
            state = state,
            ruleId = "rule",
            useDayId = useDayId,
            nowMs = now,
            includeAccumulatedGrants = true
        )
        val totalWithoutAccumulated = AppRuleGuardianOverrides.grantMillisForRule(
            state = state,
            ruleId = "rule",
            useDayId = useDayId,
            nowMs = now,
            includeAccumulatedGrants = false
        )

        assertEquals(35 * MINUTE, totalWithAccumulated)
        assertEquals(10 * MINUTE, totalWithoutAccumulated)
    }

    private fun evaluate(state: AppRuleOverrideState) = AppRuleEvaluator.evaluate(
        AppRuleSnapshot(listOf(group), listOf(rule)),
        "com.example.reader",
        "2026-08-17",
        emptyList<ForegroundSession>(),
        now,
        zone,
        overrides = state
    )

    private fun session(start: Long, end: Long) = ForegroundSession(
        useDayId = "2026-08-17",
        packageName = "com.example.reader",
        startedAtMs = start,
        endedAtMs = end
    )

    private companion object {
        const val MINUTE = 60_000L
    }
}
