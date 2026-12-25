package neth.iecal.curbox.utils

import com.google.gson.Gson
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.LegacyAppRuleMigration
import neth.iecal.curbox.data.models.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledUsageConfigMigrationTest {
    private val gson = Gson()
    private val migration = ScheduledUsageConfigMigration(gson)

    @Test
    fun pendingAppGroupsAfterFirstMigrationIsDroppedAndRulesStay() = runBlocking {
        val stored = load(LegacyAppRuleMigration.CURRENT_VERSION, USER_SNAPSHOT)
        assertTrue(migration.shouldMigrate(stored))

        val migrated = migration.migrate(stored)

        assertEquals(emptyList<Any>(), migrated.settingsChangeDelayConfig2.pendingChanges)
        assertEquals(stored.appRuleSnapshot, migrated.appRuleSnapshot)
        assertFalse(migration.shouldMigrate(migrated))
    }

    @Test
    fun pendingAppGroupsOnFirstMigrationBecomesPendingAppRules() = runBlocking {
        val stored = load(version = 0, snapshot = "{}")
        assertTrue(migration.shouldMigrate(stored))

        val migrated = migration.migrate(stored)

        val pending = migrated.settingsChangeDelayConfig2.pendingChanges.single()
        assertEquals("APP_RULES", pending.field)
        val requested = gson.fromJson(pending.newValueJson, AppRuleSnapshot::class.java)
        assertEquals(
            listOf(
                Triple("legacy-app-group:a", 60L, false),
                Triple("legacy-app-group:b", 60L, true)
            ),
            requested.appRules.map { Triple(it.appGroupId, it.allowedMinutes, it.isActive) }
        )
    }

    /** Reads a whole settings document, the way the app does, with old groups a and b on. */
    private suspend fun load(version: Int, snapshot: String): Settings {
        val document = """{
            "blockedAppGroups":$STORED_GROUPS,
            "appRuleSnapshot":$snapshot,
            "appRuleMigrationVersion":$version,
            "settingsChangeDelayConfig2":{"isEnabled":true,"delayMinutes":60,"pendingChanges":[
                {"field":"APP_GROUPS","newValueJson":${JsonPrimitive(PENDING_GROUPS)},
                 "requestedAtMs":1,"appliesAtMs":2,"appGroupEditModes":{}}
            ]}
        }"""
        val settings = GsonSerializer(gson, Settings::class.java, Settings())
            .readFrom(document.byteInputStream())
        assertEquals(
            PENDING_GROUPS,
            settings.settingsChangeDelayConfig2.pendingChanges.single().newValueJson
        )
        return settings
    }

    private companion object {
        /** What v4.4.0 stored for groups a and b after the API turned a off. */
        const val PENDING_GROUPS =
            """[{"id":"a","name":"a","selectedPackages":["com.example.a"],"config":{"schedule":{"isEveryday":true,"everydayIntervals":[{"startHour":0,"startMinute":0,"endHour":24,"endMinute":0}],"dailyIntervals":{}},"usage":{"isDailyUniform":true,"uniformLimit":60,"dailyLimits":[0,0,0,0,0,0,0]}},"isActive":false,"temporarilyDisabledUntilMs":0,"warningScreenConfig":{"message":"You can setup a custom message to appear here!","timeInterval":120000,"isDynamicIntervalSettingAllowed":false,"isProceedDisabled":false,"isWarningDialogHidden":false,"proceedDelayInSecs":15,"vibrateAndIncBrightness":false,"proceedLimitEnabled":false,"allowedProceeds":3,"proceedsTimeWindowMn":60,"isQrUnlockRequirementEnabled":false,"qrKeys":{},"isNfcUnlockRequirementEnabled":false,"nfcKeys":{},"isTypingRequirementEnabled":false,"typingSentence":"","isIntentRequirementEnabled":false,"minIntentLength":1,"isAdaptiveMathRequirementEnabled":false,"adaptiveMathQuestionCount":3,"adaptiveMathStartingLevel":3,"isFocusGoalRequirementEnabled":false,"focusGoalGroupId":"","focusGoalRequiredMinutes":60,"isOnOpenConfig":false},"blockingType":"Usage","setting":""},""" +
                """{"id":"b","name":"b","selectedPackages":["com.example.b"],"config":{"schedule":{"isEveryday":true,"everydayIntervals":[{"startHour":0,"startMinute":0,"endHour":24,"endMinute":0}],"dailyIntervals":{}},"usage":{"isDailyUniform":true,"uniformLimit":60,"dailyLimits":[0,0,0,0,0,0,0]}},"isActive":true,"temporarilyDisabledUntilMs":0,"warningScreenConfig":{"message":"You can setup a custom message to appear here!","timeInterval":120000,"isDynamicIntervalSettingAllowed":false,"isProceedDisabled":false,"isWarningDialogHidden":false,"proceedDelayInSecs":15,"vibrateAndIncBrightness":false,"proceedLimitEnabled":false,"allowedProceeds":3,"proceedsTimeWindowMn":60,"isQrUnlockRequirementEnabled":false,"qrKeys":{},"isNfcUnlockRequirementEnabled":false,"nfcKeys":{},"isTypingRequirementEnabled":false,"typingSentence":"","isIntentRequirementEnabled":false,"minIntentLength":1,"isAdaptiveMathRequirementEnabled":false,"adaptiveMathQuestionCount":3,"adaptiveMathStartingLevel":3,"isFocusGoalRequirementEnabled":false,"focusGoalGroupId":"","focusGoalRequiredMinutes":60,"isOnOpenConfig":false},"blockingType":"Usage","setting":""}]"""

        const val STORED_GROUPS =
            """[{"id":"a","name":"a","selectedPackages":["com.example.a"],"config":{"schedule":{"isEveryday":true,"everydayIntervals":[{"startHour":0,"startMinute":0,"endHour":24,"endMinute":0}],"dailyIntervals":{}},"usage":{"isDailyUniform":true,"uniformLimit":60,"dailyLimits":[0,0,0,0,0,0,0]}},"isActive":true,"temporarilyDisabledUntilMs":0,"warningScreenConfig":{"message":"You can setup a custom message to appear here!","timeInterval":120000,"isDynamicIntervalSettingAllowed":false,"isProceedDisabled":false,"isWarningDialogHidden":false,"proceedDelayInSecs":15,"vibrateAndIncBrightness":false,"proceedLimitEnabled":false,"allowedProceeds":3,"proceedsTimeWindowMn":60,"isQrUnlockRequirementEnabled":false,"qrKeys":{},"isNfcUnlockRequirementEnabled":false,"nfcKeys":{},"isTypingRequirementEnabled":false,"typingSentence":"","isIntentRequirementEnabled":false,"minIntentLength":1,"isAdaptiveMathRequirementEnabled":false,"adaptiveMathQuestionCount":3,"adaptiveMathStartingLevel":3,"isFocusGoalRequirementEnabled":false,"focusGoalGroupId":"","focusGoalRequiredMinutes":60,"isOnOpenConfig":false},"blockingType":"Usage","setting":""},""" +
                """{"id":"b","name":"b","selectedPackages":["com.example.b"],"config":{"schedule":{"isEveryday":true,"everydayIntervals":[{"startHour":0,"startMinute":0,"endHour":24,"endMinute":0}],"dailyIntervals":{}},"usage":{"isDailyUniform":true,"uniformLimit":60,"dailyLimits":[0,0,0,0,0,0,0]}},"isActive":true,"temporarilyDisabledUntilMs":0,"warningScreenConfig":{"message":"You can setup a custom message to appear here!","timeInterval":120000,"isDynamicIntervalSettingAllowed":false,"isProceedDisabled":false,"isWarningDialogHidden":false,"proceedDelayInSecs":15,"vibrateAndIncBrightness":false,"proceedLimitEnabled":false,"allowedProceeds":3,"proceedsTimeWindowMn":60,"isQrUnlockRequirementEnabled":false,"qrKeys":{},"isNfcUnlockRequirementEnabled":false,"nfcKeys":{},"isTypingRequirementEnabled":false,"typingSentence":"","isIntentRequirementEnabled":false,"minIntentLength":1,"isAdaptiveMathRequirementEnabled":false,"adaptiveMathQuestionCount":3,"adaptiveMathStartingLevel":3,"isFocusGoalRequirementEnabled":false,"focusGoalGroupId":"","focusGoalRequiredMinutes":60,"isOnOpenConfig":false},"blockingType":"Usage","setting":""}]"""

        /** A 5 minute rule the user made on the imported group b. */
        const val USER_SNAPSHOT =
            """{"appGroups":[{"id":"legacy-app-group:b","name":"b","selectedPackages":["com.example.b"]}],""" +
                """"appRules":[{"id":"mine","name":"Mine","appGroupId":"legacy-app-group:b","allowedMinutes":5}]}"""
    }
}
