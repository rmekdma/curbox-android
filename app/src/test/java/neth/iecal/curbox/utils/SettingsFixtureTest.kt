package neth.iecal.curbox.utils

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import neth.iecal.curbox.data.models.AppGroupEditMode
import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.data.models.ReelBlockingType
import neth.iecal.curbox.data.models.ReelCounterOverlayConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.TimeInterval
import neth.iecal.curbox.data.models.UiHiderConfig
import neth.iecal.curbox.data.models.UiHiderScript
import neth.iecal.curbox.plugins.StoredPluginTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reads a committed settings.json written by production code in 2026-12 and asserts literal
 * values. Gson silently drops unknown keys and unknown enum constants, so a renamed field or
 * enum constant does not fail the read and shows up here only as a missing or default value.
 * Production left these keys empty or at their defaults, where a rename would go unseen, so their
 * values are hand edited under the production key names: blockedAppGroups, manualFocusGroups,
 * autoDndGroups, grayscaleGroups, uiHiderConfig, reelCounterOverlayConfig, antiUninstallConfig2
 * and pluginTimes.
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
    fun appAndFocusGroupsSurvive() {
        val blocked = settings.blockedAppGroups.single()
        assertEquals("blocked-fx-1", blocked.id)
        assertEquals("Fixture blocked", blocked.name)
        assertEquals(listOf("com.fixture.blocked"), blocked.selectedPackages)
        assertTrue(blocked.isActive)
        assertEquals(1_800_006_000_111L, blocked.temporarilyDisabledUntilMs)

        val manual = settings.manualFocusGroups.single()
        assertEquals("manual-fx-1", manual.groupId)
        assertEquals("Fixture deep work", manual.groupName)
        assertEquals(setOf("com.fixture.chat"), manual.packages)
        assertEquals(setOf("fixture.example"), manual.keywords)
        assertEquals(FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED, manual.blockMode)
        assertFalse(manual.exitable)
        assertTrue(manual.autoTurnOnDnd)

        val dnd = settings.autoDndGroups.single()
        assertEquals("dnd-fx-1", dnd.groupId)
        assertEquals("Fixture quiet hours", dnd.groupName)
        assertFalse(dnd.autoTurnOnDnd)
        assertFalse(dnd.timeConfig.isEveryday)
        assertTrue(dnd.timeConfig.everydayIntervals.isEmpty())
        assertEquals(mapOf(3 to listOf(TimeInterval(22, 13, 23, 41))), dnd.timeConfig.dailyIntervals)

        val grayscale = settings.grayscaleGroups.single()
        assertEquals("gray-fx-1", grayscale.groupId)
        assertEquals("Fixture gray", grayscale.groupName)
        assertEquals(setOf("com.fixture.video"), grayscale.packages)
        assertEquals(listOf(TimeInterval(6, 7, 8, 9)), grayscale.timeConfig.everydayIntervals)
        assertFalse(grayscale.isActive)
    }

    @Test
    fun uiHiderOverlayAntiUninstallAndPluginStateSurvive() {
        assertEquals(
            UiHiderConfig(
                isActive = true,
                scripts = listOf(
                    UiHiderScript(
                        id = "script-fx-1",
                        packageName = "com.fixture.social",
                        label = "Fixture hide feed",
                        source = "fixture script source",
                        isEnabled = false
                    )
                ),
                enabledPresetIds = listOf("preset-fx-1")
            ),
            settings.uiHiderConfig
        )
        assertEquals(
            ReelCounterOverlayConfig(
                textSize = 41f,
                textOpacity = 63,
                bgColor = 0x123456,
                bgOpacity = 29,
                positionX = 0.25f,
                positionY = 0.75f
            ),
            settings.reelCounterOverlayConfig
        )
        assertEquals(
            AntiUninstallConfig(
                isEnabled = true,
                mode = AntiUninstallMode.COOLDOWN,
                passwordHash = "hash-fx-sha256",
                timedUnlockDays = 13,
                unlockRequestedAtMs = 1_800_007_000_222L
            ),
            settings.antiUninstallConfig2
        )
        assertFalse(settings.antiUninstallConfig2.blockSettingsApp)
        assertEquals(
            mapOf(
                "plugin-fx" to StoredPluginTime(
                    data = "{\"fixtureMinutes\":19}",
                    linkedRuleId = "rule-fx-9c3",
                    revision = "revision-fx-2"
                )
            ),
            settings.pluginTimes
        )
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
