package neth.iecal.curbox.utils

import java.time.LocalDateTime
import java.time.ZoneId
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.PendingSettingsChange
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a gated change is stored at once and when it is held. */
class SettingsChangeGateTest {
    private val oneHour = SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 60)

    @Test
    fun aStricterChangeAppliesAndDropsOnlyThatFieldsHeldChange() {
        val stored = Settings(
            isReelCounterOn = false,
            settingsChangeDelayConfig2 = oneHour.copy(
                pendingChanges = listOf(held("REEL_COUNTER", "false"), held("UI_HIDER", "{}"))
            )
        )

        val decision = SettingsChangeGate(stored).decide(stored, reelCounter(stored, true), NOW_MS)

        assertTrue(decision is GateDecision.Applied)
        assertEquals(true, decision.settings.isReelCounterOn)
        assertEquals(listOf(held("UI_HIDER", "{}")), decision.settings.pending())
    }

    @Test
    fun aWeakerChangeIsHeldForTheDelayAndReplacesTheFieldsHeldChange() {
        val stored = Settings(
            isReelCounterOn = true,
            settingsChangeDelayConfig2 = oneHour.copy(
                pendingChanges = listOf(held("REEL_COUNTER", "older"))
            )
        )

        val decision = SettingsChangeGate(stored).decide(stored, reelCounter(stored, false), NOW_MS)

        decision as GateDecision.Held
        assertEquals(NOW_MS + 3_600_000L, decision.appliesAtMs)
        assertEquals(false, decision.byUninstallProtection)
        assertEquals(true, decision.settings.isReelCounterOn)
        assertEquals(
            listOf(PendingSettingsChange("REEL_COUNTER", "false", NOW_MS, NOW_MS + 3_600_000L)),
            decision.settings.pending()
        )
    }

    @Test
    fun aStoredDelayLongerThanTheMaximumWaitsTheMaximum() {
        val stored = Settings(
            isReelCounterOn = true,
            settingsChangeDelayConfig2 = oneHour.copy(delayMinutes = 5_000)
        )

        val decision = SettingsChangeGate(stored).decide(stored, reelCounter(stored, false), NOW_MS)

        assertEquals(NOW_MS + 2_880 * 60_000L, (decision as GateDecision.Held).appliesAtMs)
    }

    @Test
    fun uninstallProtectionAloneHoldsAChangeThatIsOtherwiseDueAtOnce() {
        val stored = Settings(
            isReelCounterOn = true,
            antiUninstallConfig2 = AntiUninstallConfig(isEnabled = true),
            settingsChangeDelayConfig2 = SettingsChangeDelayConfig(requireTamperProtectionOff = true)
        )

        val decision = SettingsChangeGate(stored).decide(stored, reelCounter(stored, false), NOW_MS)

        decision as GateDecision.Held
        assertEquals(NOW_MS, decision.appliesAtMs)
        assertEquals(true, decision.byUninstallProtection)
        assertEquals(true, decision.settings.isReelCounterOn)
    }

    @Test
    fun withoutAGateAWeakerChangeAppliesAtOnce() {
        val stored = Settings(isReelCounterOn = true)

        val decision = SettingsChangeGate(stored).decide(stored, reelCounter(stored, false), NOW_MS)

        assertTrue(decision is GateDecision.Applied)
        assertEquals(false, decision.settings.isReelCounterOn)
        assertEquals(emptyList<PendingSettingsChange>(), decision.settings.pending())
    }

    @Test
    fun theStoredSettingsDecideWhatIsWeakerNotTheSettingsBuiltSoFar() {
        val stored = Settings(isReelCounterOn = true, settingsChangeDelayConfig2 = oneHour)
        val base = stored.copy(isReelCounterOn = false)

        val decision = SettingsChangeGate(stored).decide(base, reelCounter(base, false), NOW_MS)

        assertTrue(decision is GateDecision.Held)
    }

    @Test
    fun theStoredSettingsDecideWhetherAGateIsActive() {
        val tamperHold = SettingsChangeDelayConfig(requireTamperProtectionOff = true)
        val open = Settings(isReelCounterOn = true, settingsChangeDelayConfig2 = tamperHold)
        val closed = open.copy(antiUninstallConfig2 = AntiUninstallConfig(isEnabled = true))

        val openGate = SettingsChangeGate(open).decide(closed, reelCounter(closed, false), NOW_MS)
        val closedGate = SettingsChangeGate(closed).decide(open, reelCounter(open, false), NOW_MS)

        assertTrue(openGate is GateDecision.Applied)
        assertTrue(closedGate is GateDecision.Held)
    }

    @Test
    fun aBatchKeepsBothChangesAndJudgesLaterFieldsByTheStoredDelay() {
        val stored = Settings(isReelCounterOn = true, settingsChangeDelayConfig2 = oneHour)
        val gate = SettingsChangeGate(stored)
        val longer = stored.copy(settingsChangeDelayConfig2 = oneHour.copy(delayMinutes = 120))

        val first = gate.decide(
            stored,
            GatedChange(GatedSettingsField.CHANGE_DELAY, "longer", longer),
            NOW_MS
        )
        val second = gate.decide(first.settings, reelCounter(first.settings, false), NOW_MS)

        assertTrue(first is GateDecision.Applied)
        assertEquals(NOW_MS + 3_600_000L, (second as GateDecision.Held).appliesAtMs)
        assertEquals(120, second.settings.settingsChangeDelayConfig2.delayMinutes)
        assertEquals(true, second.settings.isReelCounterOn)
    }

    @Test
    fun aBatchAccumulatesHeldChanges() {
        val stored = Settings(
            isReelCounterOn = true,
            isAppUsageTrackingEnabled = true,
            settingsChangeDelayConfig2 = oneHour
        )
        val gate = SettingsChangeGate(stored)

        val first = gate.decide(stored, reelCounter(stored, false), NOW_MS)
        val second = gate.decide(
            first.settings,
            GatedChange(
                GatedSettingsField.APP_USAGE_TRACKING,
                "false",
                first.settings.copy(isAppUsageTrackingEnabled = false)
            ),
            NOW_MS
        )

        assertEquals(
            listOf("REEL_COUNTER", "APP_USAGE_TRACKING"),
            second.settings.pending().map { it.field }
        )
    }

    @Test
    fun turningGuardianExtraTimeOffAppliesAtOnceWhileTheRestOfTheChangeIsHeld() {
        val rule = AppRule(
            id = "rule",
            appGroupId = "group",
            allowedMinutes = 30,
            guardianExtraTimeAllowed = true
        )
        val group = AppRuleAppGroup("group", "Reader", listOf("com.example.reader"))
        val stored = Settings(
            appRuleSnapshot = AppRuleSnapshot(listOf(group), listOf(rule)),
            appRuleOverrideState = AppRuleOverrideState(
                useDayId = "2026-12-24",
                grants = listOf(AppRuleGuardianGrant(ruleId = "rule", useDayId = "2026-12-24"))
            ),
            settingsChangeDelayConfig2 = oneHour
        )
        val proposed = stored.copy(
            appRuleSnapshot = AppRuleSnapshot(
                listOf(group),
                listOf(rule.copy(allowedMinutes = 90, guardianExtraTimeAllowed = false))
            )
        )

        val decision = SettingsChangeGate(stored).decide(
            stored,
            GatedChange(GatedSettingsField.APP_RULES, "requested", proposed),
            NOW_MS
        )

        assertTrue(decision is GateDecision.Held)
        val live = decision.settings.appRuleSnapshot.appRules.single()
        assertEquals(30L, live.allowedMinutes)
        assertEquals(false, live.guardianExtraTimeAllowed)
        assertEquals(emptyList<AppRuleGuardianGrant>(), decision.settings.appRuleOverrideState.grants)
        assertEquals("requested", decision.settings.pending().single().newValueJson)
    }

    @Test
    fun anyOtherResetTimeIsHeldAndTodaysUsageStays() {
        val stored = resetAtFour().copy(settingsChangeDelayConfig2 = oneHour)

        listOf(3, 5).forEach { hour ->
            val decision = SettingsChangeGate(stored).decide(stored, resetTime(stored, hour), NOW_MS)

            assertEquals("the reset time changed although the delay is on", 4, decision.settings.useDayResetHour)
            assertEquals(stored, decision.settings.copy(settingsChangeDelayConfig2 = oneHour))
            assertTrue(decision is GateDecision.Held)
            assertEquals("USE_DAY_RESET_TIME", decision.settings.pending().single().field)
        }
    }

    @Test
    fun withoutAGateAnotherResetTimeStartsANewUseDayAtOnce() {
        val stored = resetAtFour()

        val decision = SettingsChangeGate(stored).decide(stored, resetTime(stored, 5), NOW_MS)

        assertTrue(decision is GateDecision.Applied)
        assertEquals("no new use day started", NOW_MS, decision.settings.useDayGenerationStartedAtMs)
        assertEquals(newUseDayAtFive(NOW_MS), decision.settings)
    }

    @Test
    fun aHeldResetTimeStartsItsUseDayWhenItIsAppliedNotWhenItWasAsked() {
        val stored = resetAtFour()
        val appliedAtMs = NOW_MS + 7_200_000L

        val due = settingsAsStoredNow(
            stored,
            GatedSettingsField.USE_DAY_RESET_TIME,
            resetTime(stored, 5).proposed,
            emptyMap(),
            appliedAtMs
        )

        assertEquals("the use day must start when applied", appliedAtMs, due.useDayGenerationStartedAtMs)
        assertEquals(newUseDayAtFive(appliedAtMs), due)
    }

    @Test
    fun theSameResetTimeChangesNothing() {
        listOf(resetAtFour(), resetAtFour().copy(settingsChangeDelayConfig2 = oneHour)).forEach { stored ->
            val decision = SettingsChangeGate(stored).decide(stored, resetTime(stored, 4), NOW_MS)

            assertTrue(decision is GateDecision.Applied)
            assertEquals("the same time started a new use day", 1_000L, decision.settings.useDayGenerationStartedAtMs)
            assertEquals(stored, decision.settings)
        }
    }

    @Test
    fun askingForTheCurrentResetTimeAgainDropsTheHeldOne() {
        val stored = resetAtFour().copy(
            settingsChangeDelayConfig2 = oneHour.copy(
                pendingChanges = listOf(held("USE_DAY_RESET_TIME", """{"hour":5,"minute":0}"""))
            )
        )

        val decision = SettingsChangeGate(stored).decide(stored, resetTime(stored, 4), NOW_MS)

        assertEquals("the same time started a new use day", 1_000L, decision.settings.useDayGenerationStartedAtMs)
        assertEquals(resetAtFour().copy(settingsChangeDelayConfig2 = oneHour), decision.settings)
    }

    private fun newUseDayAtFive(startedAtMs: Long) = resetAtFour().copy(
        useDayResetHour = 5,
        useDayGenerationStartedAtMs = startedAtMs,
        appRuleOverrideState = AppRuleOverrideState(useDayGenerationStartedAtMs = startedAtMs)
    )

    private fun resetAtFour() = Settings(
        useDayResetHour = 4,
        useDayResetMinute = 0,
        useDayGenerationStartedAtMs = 1_000L,
        appRuleOverrideState = AppRuleOverrideState(
            useDayId = "2026-12-24",
            grants = listOf(AppRuleGuardianGrant(ruleId = "rule", useDayId = "2026-12-24")),
            useDayGenerationStartedAtMs = 1_000L
        )
    )

    private fun resetTime(base: Settings, hour: Int) = GatedChange(
        GatedSettingsField.USE_DAY_RESET_TIME,
        """{"hour":$hour,"minute":0}""",
        base.copy(useDayResetHour = hour)
    )

    private fun reelCounter(base: Settings, isOn: Boolean) = GatedChange(
        GatedSettingsField.REEL_COUNTER,
        isOn.toString(),
        base.copy(isReelCounterOn = isOn)
    )

    private fun held(field: String, json: String) = PendingSettingsChange(field, json, 1L, 2L)

    private fun Settings.pending() = settingsChangeDelayConfig2.pendingChanges

    private companion object {
        /** Midday, so no use day boundary is near. */
        val NOW_MS = LocalDateTime.of(2026, 12, 24, 12, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
