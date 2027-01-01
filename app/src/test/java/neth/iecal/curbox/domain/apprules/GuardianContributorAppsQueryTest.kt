package neth.iecal.curbox.domain.apprules

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleConditionProgress
import neth.iecal.curbox.data.models.AppRuleGuardianDenial
import neth.iecal.curbox.data.models.AppRuleRestConfig
import neth.iecal.curbox.data.models.AppRuleGuardianSkip
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.ForegroundSession
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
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
        val rest = RULE.copy(restConfig = REST, guardianExtraTimeAllowed = false)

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

    @Test
    fun anAppAnotherRuleDeniesIsLeftOut() {
        val denial = denial(unmet = listOf("math"))

        assertEquals(listOf("math" to listOf("math.a", "math.b")), shownApps(denial))
        assertEquals(
            listOf("math" to listOf("math.b")),
            shownApps(denial, rules = listOf(RULE, LOCK), groups = GROUPS + LOCKED_MATH_A)
        )
    }

    /** The denying rule itself covers all apps and opens only after ten minutes of math. */
    @Test
    fun anAllAppsRuleLocksItsOwnContributorAppsUnlessTheyAreExcluded() {
        val denial = denial(unmet = listOf("math"))
        val allApps = RULE.copy(
            scope = AppRuleScope(includeAllApps = true),
            contributorGroupConditionMinutes = mapOf("math" to 10L),
            allowedMinutes = 30L
        )
        val excluded = allApps.copy(
            scope = AppRuleScope(includeAllApps = true, excludedGroupIds = setOf("math"))
        )

        assertEquals(NOTHING, shownApps(denial, rule = allApps))
        assertEquals(
            listOf("math" to listOf("math.a", "math.b")),
            shownApps(denial, rule = excluded)
        )
    }

    @Test
    fun nothingIsShownWhenEveryAppOfOneShortGroupIsLocked() {
        val groups = GROUPS + LOCKED_ENGLISH
        val together = arrayOf(denial(unmet = listOf("math", "english")))
        val apart = arrayOf(
            denial(unmet = listOf("math")),
            denial(unmet = listOf("english"), ruleId = OTHER_RULE.id)
        )

        listOf(together, apart).forEach { denials ->
            val rules = listOf(RULE, OTHER_RULE)

            assertEquals(
                listOf("math", "english"),
                shownApps(*denials, rules = rules, groups = groups).map { it.first }
            )
            assertEquals(
                NOTHING,
                shownApps(*denials, rules = rules + LOCK, groups = groups)
            )
        }
    }

    @Test
    fun aTotalShortfallKeepsTheOtherGroupsWhenOneGroupIsLocked() {
        val shown = shownApps(
            denial(totalUnmet = true),
            rules = listOf(RULE, LOCK),
            groups = GROUPS + LOCKED_ENGLISH
        )

        assertEquals(listOf("math", "science"), shown.map { it.first })
    }

    @Test
    fun anAppOfASkippedRuleIsShown() {
        val skip = AppRuleGuardianSkip(
            ruleId = LOCK.id,
            useDayId = TODAY,
            skipUntilMs = NOW_MS + MINUTE,
            skipFromMs = NOW_MS - MINUTE
        )
        val generation = Settings(useDayGenerationStartedAtMs = GENERATION)
        val skipped = generation.copy(
            appRuleOverrideState = AppRuleOverrideState(
                useDayId = TODAY,
                useDayGenerationStartedAtMs = GENERATION,
                skips = listOf(skip)
            )
        )

        assertEquals(listOf("math.b"), mathApps(LOCK, settings = generation))
        assertEquals(listOf("math.a", "math.b"), mathApps(LOCK, settings = skipped))
    }

    @Test
    fun anAppOpenedByGuardianExtraTimeIsShown() {
        val granted = Settings(
            appRuleOverrideState = AppRuleOverrideState(
                useDayId = TODAY,
                grants = listOf(AppRuleGuardianGrant(LOCK.id, TODAY, NOW_MS - MINUTE, MINUTE))
            )
        )

        assertEquals(listOf("math.b"), mathApps(LOCK))
        assertEquals(listOf("math.a", "math.b"), mathApps(LOCK, settings = granted))
    }

    @Test
    fun useFromBeforeAUsageResetDoesNotLockAnApp() {
        val limit = LOCK.copy(allowedMinutes = 10L)
        val reset = Settings(useDayGenerationStartedAtMs = GENERATION)
        val before = session(TODAY, startedAtMs = NOW_MS - 30 * MINUTE)
        val after = before.copy(useDayGenerationStartedAtMs = GENERATION)

        assertEquals(listOf("math.b"), mathApps(limit, sessions = listOf(before)))
        assertEquals(
            listOf("math.a", "math.b"),
            mathApps(limit, settings = reset, sessions = listOf(before))
        )
        assertEquals(listOf("math.b"), mathApps(limit, settings = reset, sessions = listOf(after)))
    }

    /** The app was used at 04:10 in Seoul, and it is 05:00 now. */
    @Test
    fun useFromBeforeTheChosenResetTimeDoesNotLockAnApp() {
        val limit = LOCK.copy(allowedMinutes = 10L)
        val used = listOf(session("2026-10-04", startedAtMs = NOW_MS - 50 * MINUTE))
        val notYetReset = Settings(useDayResetHour = 6, useDayResetMinute = 0)
        val alreadyReset = Settings(useDayResetHour = 4, useDayResetMinute = 30)

        assertEquals(listOf("math.b"), mathApps(limit, settings = notYetReset, sessions = used))
        assertEquals(
            listOf("math.a", "math.b"),
            mathApps(limit, settings = alreadyReset, sessions = used)
        )
    }

    @Test
    fun anEssentialAppIsNotLockedByAnAllAppsRule() {
        val denial = denial(unmet = listOf("math"))
        val rules = listOf(RULE, ALL_APPS_LOCK)

        assertEquals(NOTHING, shownApps(denial, rules = rules))
        assertEquals(
            listOf("math" to listOf("math.a")),
            shownApps(denial, rules = rules, essential = setOf("math.a"))
        )
    }

    @Test
    fun aRestRuleOnAContributorAppDoesNotLockIt() {
        val rest = LOCK.copy(restConfig = REST, guardianExtraTimeAllowed = false)

        assertEquals(listOf("math.b"), mathApps(LOCK))
        assertEquals(listOf("math.a", "math.b"), mathApps(rest))
        assertEquals(listOf("math.b"), mathApps(rest, LOCK.copy(id = "second")))
    }

    @Test
    fun aRuleTimeRangeIsReadInTheEnforcementZone() {
        val nowInSeoul = LOCK.copy(timeRanges = listOf(AppRuleTimeRange(4 * 60, 6 * 60)))
        val nowInUtc = LOCK.copy(timeRanges = listOf(AppRuleTimeRange(19 * 60, 21 * 60)))

        // The device zone differs from the enforcement zone here.
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            assertEquals(listOf("math.b"), mathApps(nowInSeoul))
            assertEquals(listOf("math.a", "math.b"), mathApps(nowInUtc))
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun invalidStoredRulesShowNothing() {
        val invalidRest = LOCK.copy(restConfig = AppRuleRestConfig(), guardianExtraTimeAllowed = false)

        assertEquals(emptyList<String>(), mathApps(invalidRest))
    }

    /** The math apps shown for a math shortfall while [locks] also apply, math.a being locked. */
    private fun mathApps(
        vararg locks: AppRule,
        settings: Settings = Settings(),
        sessions: List<ForegroundSession> = emptyList()
    ): List<String> = shownApps(
        denial(unmet = listOf("math")),
        rules = listOf(RULE) + locks,
        groups = GROUPS + LOCKED_MATH_A,
        settings = settings,
        sessions = sessions
    ).flatMap { it.second }

    /** Twenty minutes of math.a. */
    private fun session(useDayId: String, startedAtMs: Long) = ForegroundSession(
        useDayId = useDayId,
        packageName = "math.a",
        startedAtMs = startedAtMs,
        endedAtMs = startedAtMs + 20 * MINUTE
    )

    /** Groups and apps in the order shown. The app value is just the package name here. */
    private fun shownApps(
        vararg denials: AppRuleGuardianDenial,
        rule: AppRule = RULE,
        rules: List<AppRule> = listOf(rule),
        groups: List<AppRuleAppGroup> = GROUPS,
        unopenable: Set<String> = emptySet(),
        settings: Settings = Settings(),
        sessions: List<ForegroundSession> = emptyList(),
        essential: Set<String> = emptySet()
    ): List<Pair<String, List<String>>> = runBlocking {
        val stored = settings.copy(
            appRuleSnapshot = AppRuleSnapshot(appGroups = groups, appRules = rules)
        )
        GuardianContributorAppsQuery(
            effectiveSettings = MutableStateFlow(stored),
            sessionRepository = FakeSessionRepository(sessions),
            packageScopeReader = AppRulePackageScopeReader(
                launchableReader = { emptySet() },
                essentialReader = { essential }
            ),
            appLookup = { packageName -> packageName.takeUnless { it in unopenable } },
            clock = Clock.fixed(Instant.ofEpochMilli(NOW_MS), ZoneOffset.UTC),
            currentZone = { ZoneId.of("Asia/Seoul") }
        ).groups(denials.toList()).map { it.id to it.apps }
    }

    /** Like the stored ledger, a read sees only the rows of its use day and generation. */
    private class FakeSessionRepository(private val rows: List<ForegroundSession>) :
        CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) =
            0L

        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit

        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit

        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit

        override suspend fun sessionsForUseDay(useDayId: String) = sessionsForUseDay(useDayId, 0L)

        override suspend fun sessionsForUseDay(useDayId: String, generationStartedAtMs: Long) =
            rows.filter {
                it.useDayId == useDayId && it.useDayGenerationStartedAtMs == generationStartedAtMs
            }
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

        /** 05:00 on 2026-10-05 in Seoul, and the evening before in UTC. */
        val NOW_MS = Instant.parse("2026-10-04T20:00:00Z").toEpochMilli()
        val LOCKED_MATH_A = AppRuleAppGroup("locked", "Locked", listOf("math.a"))
        val LOCK = AppRule(id = "lock", name = "Lock", appGroupId = "locked", allowedMinutes = 0L)
        val LOCKED_ENGLISH = AppRuleAppGroup("locked", "Locked", listOf("english.a"))
        val ALL_APPS_LOCK = AppRule(
            id = "all",
            name = "All apps",
            scope = AppRuleScope(includeAllApps = true),
            allowedMinutes = 0L
        )
        val REST = AppRuleRestConfig(
            usageLimitMinutes = 10L,
            restWindowMinutes = 60L,
            requiredRestMinutes = 30L
        )
        const val TODAY = "2026-10-05"
        const val GENERATION = 77L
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
