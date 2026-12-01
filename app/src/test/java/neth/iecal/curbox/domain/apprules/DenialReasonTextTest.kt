package neth.iecal.curbox.domain.apprules

import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** English templates as shipped in values/strings.xml, so the expected text reads like the screen. */
private object EnglishStrings : DenialStrings {
    override val bullet = "•"
    override val conditionNotMetTitle = "Usage condition not met"
    override val timeExhaustedTitle = "Available time exhausted"
    override val totalConditionName = "Total"
    override val unknownGroupName = "Unknown app group (check rule settings)"
    override fun usage(current: Long, required: Long) = "${current}m/${required}m"
    override fun shortfall(minutes: Long) = "$minutes min needed"
    override fun ruleStatus(ruleName: String, status: String) = "$ruleName\n$status"
}

class DenialReasonTextTest {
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

    private val exhausted = AppRuleGuardianDenial(
        ruleId = "a", ruleName = "Social", reason = "status",
        isAllowanceExhausted = true, usedMinutes = 30, totalAllowedMinutes = 45
    )
    private val conditions = AppRuleGuardianDenial(
        ruleId = "b", ruleName = "Games", reason = "status",
        conditionProgresses = listOf(
            unmet("t", "", 19, 20, total = true),
            unmet("g", "Study", 5, 15),
            unmet("x", "", 0, 10)
        )
    )
    private val other = AppRuleGuardianDenial(ruleId = "c", ruleName = "Rest", reason = "Resting until 9")

    @Test
    fun exhaustedAllowanceShowsUsedOverAllowedTime() {
        assertEquals(
            "Social\nAvailable time exhausted\n• 30m/45m",
            DenialReasonText.plain(listOf(exhausted), EnglishStrings)
        )
    }

    @Test
    fun unmetConditionsShowProgressAndMinutesStillNeededPerCondition() {
        assertEquals(
            "Games\nUsage condition not met" +
                "\n• Total: 19m/20m (1 min needed)" +
                "\n• Study: 5m/15m (10 min needed)" +
                "\n• Unknown app group (check rule settings): 0m/10m (10 min needed)",
            DenialReasonText.plain(listOf(conditions), EnglishStrings)
        )
    }

    @Test
    fun severalDenialsAreAllListedInOrderSeparatedByABlankLine() {
        assertEquals(
            "Social\nAvailable time exhausted\n• 30m/45m" +
                "\n\n" +
                "Games\nUsage condition not met\n• Total: 19m/20m (1 min needed)",
            DenialReasonText.plain(
                listOf(
                    exhausted,
                    conditions.copy(conditionProgresses = conditions.conditionProgresses.take(1))
                ),
                EnglishStrings
            )
        )
    }

    @Test
    fun otherDenialsKeepTheStatusTextOnTheGuardianScreenButNotOnTheCover() {
        assertEquals("Rest\nResting until 9", DenialReasonText.plain(listOf(other), EnglishStrings))
        assertEquals(
            "Rest",
            DenialReasonText.plain(listOf(other), EnglishStrings, includeStatus = false)
        )
    }

    @Test
    fun ruleNamesAndMinuteFiguresAreBoldAndTheRestIsNot() {
        val runs = DenialReasonText.runs(listOf(exhausted), EnglishStrings)

        assertTrue(runs.single { it.text == "Social" }.bold)
        assertTrue(runs.single { it.text == "30m/45m" }.bold)
        assertTrue(runs.filter { !it.bold }.none { it.text.contains("30m") })
    }

    @Test
    fun noDenialsGiveNoText() {
        assertEquals("", DenialReasonText.plain(emptyList(), EnglishStrings))
    }
}
