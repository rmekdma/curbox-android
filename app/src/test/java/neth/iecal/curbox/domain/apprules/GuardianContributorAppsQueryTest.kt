package neth.iecal.curbox.domain.apprules

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleRestConfig
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

class GuardianContributorAppsQueryTest {
    @Test
    fun onlyAppsOfGroupsThatFallShortAreShown() {
        val shown = shownApps(denial(unmet = listOf("math"), met = listOf("english")))

        assertEquals(listOf("math" to listOf("math.a", "math.b")), shown)
    }

    @Test
    fun anUnmetTotalConditionDoesNotAddGroupsThatAreMet() {
        val shown = shownApps(
            denial(unmet = listOf("english"), met = listOf("math"), totalUnmet = true)
        )

        assertEquals(listOf("english" to listOf("english.a")), shown)
    }

    @Test
    fun groupsFollowTheOrderStoredInTheRule() {
        val reordered = RULE.copy(contributorGroupIds = linkedSetOf("science", "math"))

        val shown = shownApps(denial(unmet = listOf("math", "science")), rule = reordered)

        assertEquals(listOf("science", "math"), shown.map { it.first })
    }

    @Test
    fun anAppThatCannotBeOpenedLeavesTheRestOfItsGroup() {
        val shown = shownApps(denial(unmet = listOf("math")), unopenable = setOf("math.a"))

        assertEquals(listOf("math" to listOf("math.b")), shown)
    }

    @Test
    fun nothingIsShownWhenOneShortGroupHasNoAppToOpen() {
        val denial = denial(unmet = listOf("math", "english"))

        assertEquals(listOf("math", "english"), shownApps(denial).map { it.first })
        assertEquals(NOTHING, shownApps(denial, unopenable = setOf("english.a")))
    }

    @Test
    fun aRuleThatIsGoneShowsNothing() {
        assertEquals(NOTHING, shownApps(denial(unmet = listOf("math"), ruleId = "removed")))
    }

    @Test
    fun aRestRuleShowsNothing() {
        val rest = RULE.copy(restConfig = AppRuleRestConfig())

        assertEquals(NOTHING, shownApps(denial(unmet = listOf("math")), rule = rest))
    }

    /** The missing group has no condition of its own, so the denial never names it. */
    @Test
    fun aRuleWithAnyMissingContributorGroupShowsNothing() {
        val groups = GROUPS.filterNot { it.id == "science" }

        assertEquals(NOTHING, shownApps(denial(unmet = listOf("math")), groups = groups))
    }

    @Test
    fun reasonsThisDoesNotHandleYetShowNothing() {
        assertEquals(NOTHING, shownApps(denial(totalUnmet = true, met = listOf("math"))))
        assertEquals(NOTHING, shownApps(denial(exhausted = true)))
        assertEquals(NOTHING, shownApps(denial(exhausted = true, unmet = listOf("math"))))
        assertEquals(NOTHING, shownApps(denial()))
    }

    @Test
    fun severalDenyingRulesShowNothingYet() {
        val denial = denial(unmet = listOf("math"))

        assertEquals(NOTHING, shownApps(denial, denial.copy(ruleId = "other")))
    }

    /** Groups and apps in the order shown. The app value is just the package name here. */
    private fun shownApps(
        vararg denials: AppRuleGuardianDenial,
        rule: AppRule = RULE,
        groups: List<AppRuleAppGroup> = GROUPS,
        unopenable: Set<String> = emptySet()
    ): List<Pair<String, List<String>>> = runBlocking {
        val settings = Settings(
            appRuleSnapshot = AppRuleSnapshot(appGroups = groups, appRules = listOf(rule))
        )
        GuardianContributorAppsQuery(MutableStateFlow(settings)) { packageName ->
            packageName.takeUnless { it in unopenable }
        }.groups(denials.toList()).map { it.id to it.apps }
    }

    private fun denial(
        unmet: List<String> = emptyList(),
        met: List<String> = emptyList(),
        totalUnmet: Boolean = false,
        ruleId: String = RULE.id,
        exhausted: Boolean = false
    ) = AppRuleGuardianDenial(
        ruleId = ruleId,
        ruleName = "Games",
        isAllowanceExhausted = exhausted,
        conditionProgresses = buildList {
            if (totalUnmet) {
                add(progress(AppRuleConditionProgress.CONDITION_ID_TOTAL, 0L).copy(isTotalCondition = true))
            }
            unmet.forEach { add(progress(it, 0L)) }
            met.forEach { add(progress(it, 10 * MINUTE).copy(isMet = true)) }
        }
    )

    private fun progress(id: String, currentMillis: Long) = AppRuleConditionProgress(
        conditionId = id,
        currentMillis = currentMillis,
        requiredMillis = 10 * MINUTE
    )

    private companion object {
        const val MINUTE = 60_000L
        val NOTHING = emptyList<Pair<String, List<String>>>()
        val GROUPS = listOf(
            AppRuleAppGroup("math", "Math", listOf("math.a", "math.b")),
            AppRuleAppGroup("english", "English", listOf("english.a")),
            AppRuleAppGroup("science", "Science", listOf("science.a"))
        )
        val RULE = AppRule(
            id = "games",
            name = "Games",
            contributorGroupIds = linkedSetOf("math", "english", "science"),
            usageConditionEnabled = true
        )
    }
}
