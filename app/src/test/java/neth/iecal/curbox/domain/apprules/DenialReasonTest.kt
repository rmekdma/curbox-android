package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DenialReasonTest {
    private val minute = 60_000L

    private fun unmet(id: String, name: String, current: Long, required: Long, total: Boolean = false) =
        AppRuleConditionProgress(
            conditionId = id,
            conditionName = name,
            currentMillis = current * minute,
            requiredMillis = required * minute,
            isMet = false,
            isTotalCondition = total
        )

    @Test
    fun exhaustedAllowanceReportsUsedAndAllowedMinutes() {
        val denial = AppRuleGuardianDenial(
            ruleId = "r1", ruleName = "Social", reason = "status",
            isAllowanceExhausted = true, usedMinutes = 30, totalAllowedMinutes = 45
        )

        assertEquals(DenialReason.TimeExhausted("Social", 30, 45), DenialReason.of(denial))
    }

    @Test
    fun unmetConditionsReportOnlyTheOnesWithAShortfallAndRoundUpMinutes() {
        val met = AppRuleConditionProgress(
            conditionId = "m", conditionName = "Met", currentMillis = 20 * minute,
            requiredMillis = 20 * minute, isMet = true
        )
        val short = AppRuleConditionProgress(
            conditionId = "s", conditionName = "Study", currentMillis = 5 * minute,
            requiredMillis = 15 * minute + 1_000L, isMet = false
        )
        val denial = AppRuleGuardianDenial(
            ruleId = "r1", ruleName = "Games", reason = "status",
            conditionProgresses = listOf(met, short)
        )

        val reason = DenialReason.of(denial) as DenialReason.ConditionsNotMet

        assertEquals(listOf("s"), reason.conditions.map { it.conditionId })
        assertEquals(11L, reason.conditions.single().shortfallMinutes)
    }

    @Test
    fun exhaustedAllowanceWinsOverConditionsUnlessEarnedAllowanceIsOn() {
        val base = AppRuleGuardianDenial(
            ruleId = "r1", ruleName = "Social", reason = "status",
            conditionProgresses = listOf(unmet("s", "Study", 10, 20)),
            isAllowanceExhausted = true, usedMinutes = 30, totalAllowedMinutes = 30
        )

        assertTrue(DenialReason.of(base) is DenialReason.TimeExhausted)
        assertTrue(DenialReason.of(base.copy(earnedAllowanceEnabled = true)) is DenialReason.ConditionsNotMet)
    }

    @Test
    fun otherDenialsKeepTheRuleNameAndStatusText() {
        val denial = AppRuleGuardianDenial(ruleId = "r1", ruleName = "Rest", reason = "Resting until 9")

        assertEquals(DenialReason.Other("Rest", "Resting until 9"), DenialReason.of(denial))
    }
}
