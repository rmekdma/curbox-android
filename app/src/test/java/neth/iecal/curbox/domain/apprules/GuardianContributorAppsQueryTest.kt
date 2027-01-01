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
    fun onlyTheTotalConditionFallingShortShowsEveryContributorGroup() {
        val shown = shownApps(denial(totalUnmet = true, met = listOf("math")))

        assertEquals(ALL_GROUPS, shown)
    }

    @Test
    fun aTotalShortfallSkipsAGroupWithNoAppToOpen() {
        val shown = shownApps(denial(totalUnmet = true), unopenable = setOf("english.a"))

        assertEquals(listOf("math", "science"), shown.map { it.first })
    }

    @Test
    fun anExhaustedAllowanceShowsEveryContributorGroupOnlyWhenItCanBeEarned() {
        assertEquals(ALL_GROUPS, shownApps(denial(exhausted = true, earnedAllowance = true)))
        assertEquals(NOTHING, shownApps(denial(exhausted = true)))
        assertEquals(NOTHING, shownApps(denial(exhausted = true, unmet = listOf("math"))))
    }

    /** The denial text names the short group here, so the icons follow it. */
    @Test
    fun anEarnableAllowanceWithAShortGroupShowsThatGroup() {
        val shown = shownApps(
            denial(exhausted = true, earnedAllowance = true, unmet = listOf("math"))
        )

        assertEquals(listOf("math"), shown.map { it.first })
    }

    @Test
    fun anyOtherReasonShowsNothing() {
        assertEquals(NOTHING, shownApps(denial()))
        assertEquals(NOTHING, shownApps(denial(earnedAllowance = true, met = listOf("math"))))
    }

    @Test
    fun nothingIsShownWhenOneDenyingRuleCannotBeLiftedWithApps() {
        val liftable = denial(unmet = listOf("math"))
        val stuck = denial(exhausted = true, ruleId = OTHER_RULE.id)
        val rules = listOf(RULE, OTHER_RULE)

        assertEquals(listOf("math"), shownApps(liftable, rules = rules).map { it.first })
        assertEquals(NOTHING, shownApps(liftable, stuck, rules = rules))
        assertEquals(NOTHING, shownApps(stuck, liftable, rules = rules))
    }

    @Test
    fun nothingIsShownWhenOneDenyingRuleHasNoAppToOpen() {
        val math = denial(unmet = listOf("math"))
        val english = denial(unmet = listOf("english"), ruleId = OTHER_RULE.id)
        val rules = listOf(RULE, OTHER_RULE)

        assertEquals(
            listOf("math", "english"),
            shownApps(math, english, rules = rules).map { it.first }
        )
        assertEquals(
            NOTHING,
            shownApps(math, english, rules = rules, unopenable = setOf("english.a"))
        )
    }

    /** The rules are stored in the other order, so only the denial order can give this result. */
    @Test
    fun groupsOfSeveralRulesAppearOnceInDenialThenRuleOrder() {
        val first = RULE.copy(contributorGroupIds = linkedSetOf("science", "english"))
        val second = OTHER_RULE.copy(contributorGroupIds = linkedSetOf("english", "math"))

        val shown = shownApps(
            denial(totalUnmet = true),
            denial(totalUnmet = true, ruleId = second.id),
            rules = listOf(second, first)
        )

        assertEquals(listOf("science", "english", "math"), shown.map { it.first })
    }

    @Test
    fun anAppInSeveralGroupsIsShownInEach() {
        val groups = listOf(
            AppRuleAppGroup("math", "Math", listOf("shared", "math.a")),
            AppRuleAppGroup("english", "English", listOf("shared")),
            AppRuleAppGroup("science", "Science", listOf("science.a"))
        )

        val shown = shownApps(denial(unmet = listOf("math", "english")), groups = groups)

        assertEquals(
            listOf("math" to listOf("shared", "math.a"), "english" to listOf("shared")),
            shown
        )
    }

    /** Groups and apps in the order shown. The app value is just the package name here. */
    private fun shownApps(
        vararg denials: AppRuleGuardianDenial,
        rule: AppRule = RULE,
        rules: List<AppRule> = listOf(rule),
        groups: List<AppRuleAppGroup> = GROUPS,
        unopenable: Set<String> = emptySet()
    ): List<Pair<String, List<String>>> = runBlocking {
        val settings = Settings(
            appRuleSnapshot = AppRuleSnapshot(appGroups = groups, appRules = rules)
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
        exhausted: Boolean = false,
        earnedAllowance: Boolean = false
    ) = AppRuleGuardianDenial(
        ruleId = ruleId,
        ruleName = "Games",
        isAllowanceExhausted = exhausted,
        earnedAllowanceEnabled = earnedAllowance,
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
        val ALL_GROUPS = listOf(
            "math" to listOf("math.a", "math.b"),
            "english" to listOf("english.a"),
            "science" to listOf("science.a")
        )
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
        val OTHER_RULE = RULE.copy(id = "videos", name = "Videos")
    }
}
