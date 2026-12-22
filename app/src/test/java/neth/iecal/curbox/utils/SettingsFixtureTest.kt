package neth.iecal.curbox.utils

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppGroupEditMode
import neth.iecal.curbox.data.models.ReelBlockingType
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reads a committed settings.json written by production code in 2026-12 and asserts literal
 * values. Gson silently drops unknown keys and unknown enum constants, so a renamed field or
 * enum constant does not fail the read and shows up here only as a missing or default value.
 * Never regenerate the fixture from the current model: that would hide exactly that break.
 */
class SettingsFixtureTest {
    private val settings: Settings = runBlocking {
        val stream = checkNotNull(javaClass.classLoader!!.getResourceAsStream("settings-fixture-2026-12.json")) {
            "settings-fixture-2026-12.json missing from test resources"
        }
        stream.use { GsonSerializer(Gson(), Settings::class.java, Settings()).readFrom(it) }
    }

    @Test
    fun topLevelScalarsAndFeatureConfigsSurvive() {
        assertEquals("focus-fx-1" to 1_800_000_000_123L, settings.activeManualFocusGroupId)
        assertFalse(settings.isReelCounterOn)
        assertFalse(settings.isAppUsageTrackingEnabled)
        assertFalse(settings.isWebsiteUsageTrackingEnabled)
        assertEquals(listOf("com.fixture.ignored"), settings.usageTrackerIgnoredApps)
        assertEquals(1_800_001_000_999L, settings.nextWebsiteRecheckTime)
        assertEquals(4, settings.appRuleMigrationVersion)

        val reel = settings.reelBlockerConfig
        assertTrue(reel.isActive)
        assertEquals(1_800_000_555_000L, reel.temporarilyDisabledUntilMs)
        assertEquals(listOf("com.fixture.keepreels"), reel.excludedPackages)
        @Suppress("DEPRECATION")
        assertEquals(ReelBlockingType.USAGE, reel.blockingType)
        assertEquals(17L, reel.config?.usage?.uniformLimit)

        val keyword = settings.keywordBlockerConfig
        assertTrue(keyword.isActive)
        assertTrue(keyword.blockAllExceptSupported)
        assertEquals(listOf("zebrafish", "quokka"), keyword.keywordGroups.single().selectedKeywords)

        assertEquals(listOf("com.fixture.mindful"), settings.mindfulMessageConfig.selectedApps)
        assertEquals(23f, settings.mindfulMessageConfig.textSize, 0f)
        assertTrue(settings.serviceProtectionConfig.isEnabled)
        assertFalse(settings.serviceProtectionConfig.selfHealWithShizuku)
    }

    @Test
    fun appRuleSnapshotKeepsNestedFieldsAndGroupHistory() {
        val group = settings.appRuleSnapshot.appGroups.single()
        assertEquals("grp-fx-7a1", group.id)
        assertEquals(listOf("com.fixture.reader", "com.fixture.news"), group.selectedPackages)
        val version = group.membershipHistory.single()
        assertEquals(1_700_000_001_234L, version.effectiveFromMs)
        assertEquals(listOf("com.fixture.reader"), version.selectedPackages)

        val rule = settings.appRuleSnapshot.appRules.single()
        assertEquals("rule-fx-9c3", rule.id)
        assertFalse(rule.isActive)
        assertEquals(setOf(1, 3, 5), rule.weekdays)
        assertEquals(37L, rule.allowedMinutes)
        assertEquals(setOf("grp-fx-7a1"), rule.scope.includedGroupIds)
        assertEquals(setOf("grp-fx-excl"), rule.scope.excludedGroupIds)
        assertEquals(listOf(421 to 600, 700 to 1013), rule.timeRanges.map { it.startMinute to it.endMinute })
        assertEquals(setOf("grp-fx-contrib"), rule.contributorGroupIds)
        assertTrue(rule.usageConditionEnabled)
        assertEquals(11L, rule.usageConditionMinutes)
        assertEquals(mapOf("grp-fx-contrib" to 13L), rule.contributorGroupConditionMinutes)
        assertTrue(rule.earnedAllowanceEnabled)
        assertTrue(rule.rolloverEnabled)
        assertEquals(setOf(0, 6), rule.unlockDays)
        assertFalse(rule.guardianExtraTimeAllowed)
        val rest = checkNotNull(rule.restConfig)
        assertEquals(Triple(45L, 90L, 15L), Triple(rest.usageLimitMinutes, rest.restWindowMinutes, rest.requiredRestMinutes))
    }

    @Test
    fun useDayGuardianAndDelayStateSurvive() {
        assertEquals(5, settings.useDayResetHour)
        assertEquals(47, settings.useDayResetMinute)
        assertEquals(1_800_003_000_333L, settings.useDayGenerationStartedAtMs)

        val guardian = settings.guardianAuthConfig
        assertEquals("salt-fx-b64", guardian.passwordSalt)
        assertEquals("verifier-fx-b64", guardian.passwordVerifier)
        assertEquals(99_991, guardian.kdfIterations)

        val overrides = settings.appRuleOverrideState
        assertEquals("2026-12-08", overrides.useDayId)
        assertEquals(1_800_003_000_333L, overrides.useDayGenerationStartedAtMs)
        val grant = overrides.grants.single()
        assertEquals(600_000L, grant.grantedMillis)
        assertTrue(grant.isFromAccumulatedPool)
        assertEquals(mapOf("plugin-fx" to 42_000L), grant.contributedMillisByPlugin)
        val skip = overrides.skips.single()
        assertEquals(1_800_005_000_555L, skip.skipUntilMs)
        assertEquals(1_800_004_500_000L, skip.skipFromMs)

        val pool = settings.appRuleRolloverState.poolFor("rule-fx-9c3")
        assertEquals(71L, pool.accumulatedMinutes)
        assertEquals("2026-12-07", pool.lastSettledUseDayId)

        val delay = settings.settingsChangeDelayConfig2
        assertTrue(delay.isEnabled)
        assertEquals(1234, delay.delayMinutes)
        assertTrue(delay.requireTamperProtectionOff)
        val pending = delay.pendingChanges.single()
        assertEquals("APP_RULES", pending.field)
        assertEquals(1_800_002_999_222L, pending.appliesAtMs)
        assertEquals(mapOf("grp-fx-7a1" to AppGroupEditMode.CURRENT_USE_DAY_START), pending.appGroupEditModes)
    }
}
