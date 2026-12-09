package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppGroup
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AutoDndGroup
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.GrayscaleGroup
import neth.iecal.curbox.data.models.KeywordBlocker
import neth.iecal.curbox.data.models.MindfulMessageConfig
import neth.iecal.curbox.data.models.ReelBlocker
import neth.iecal.curbox.data.models.ReelBlockerConfig
import neth.iecal.curbox.data.models.ScheduledUsageConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import neth.iecal.curbox.data.models.UiHiderConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * For every [GatedSettingsField], the public `DataStoreManager.updateX` that edits it must park a
 * weakening value behind the change delay instead of storing it. AGENTS.md says the compiler does
 * not check that an `updateX` goes through the gate, so this is the check.
 *
 * It needs a real DataStore (MultiProcessDataStore uses a native counter, and the deferral path
 * touches Handler and JobScheduler), so it is an instrumentation test. [caseFor] has no `else`:
 * a new [GatedSettingsField] without a case does not compile.
 */
@RunWith(Parameterized::class)
class SettingsChangeDelayGateTest(private val field: GatedSettingsField) {

    private class GateCase(
        /** A stored value for [field] that is active, so any weaker value must be delayed. */
        val seed: (Settings) -> Settings,
        /** Calls the production `updateX` with a value that is weaker than [seed]. */
        val weaken: suspend (DataStoreManager) -> Unit,
        /** The part of [Settings] that [field] owns, read independently of DataStoreManager. */
        val value: (Settings) -> Any
    )

    companion object {
        private const val DELAY_MINUTES = 60
        private val activeSchedule = ScheduledUsageConfig()

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun fields(): List<GatedSettingsField> = GatedSettingsField.values().toList()

        private fun caseFor(field: GatedSettingsField): GateCase = when (field) {
            GatedSettingsField.APP_GROUPS -> GateCase(
                seed = {
                    it.copy(
                        blockedAppGroups = listOf(
                            AppGroup(
                                id = "legacy-group",
                                name = "Legacy group",
                                selectedPackages = listOf("com.example.legacy"),
                                config = activeSchedule,
                                isActive = true
                            )
                        )
                    )
                },
                weaken = { it.updateAppGroups(emptyList()) },
                value = { it.blockedAppGroups }
            )
            GatedSettingsField.APP_RULES -> GateCase(
                seed = {
                    it.copy(
                        appRuleSnapshot = AppRuleSnapshot(
                            appGroups = listOf(
                                AppRuleAppGroup(
                                    id = "rule-group",
                                    name = "Rule group",
                                    selectedPackages = listOf("com.example.rule")
                                )
                            ),
                            appRules = listOf(
                                AppRule(
                                    id = "rule",
                                    name = "Rule",
                                    isActive = true,
                                    startMinute = 0,
                                    endMinute = 1440,
                                    appGroupId = "rule-group",
                                    allowedMinutes = 30L
                                )
                            )
                        )
                    )
                },
                weaken = { it.updateAppRuleSnapshot(AppRuleSnapshot()) },
                value = { it.appRuleSnapshot }
            )
            GatedSettingsField.AUTO_DND_GROUPS -> GateCase(
                seed = {
                    it.copy(autoDndGroups = listOf(AutoDndGroup(groupId = "dnd", groupName = "Dnd")))
                },
                weaken = { it.updateAutoDndGroups(emptyList()) },
                value = { it.autoDndGroups }
            )
            GatedSettingsField.REEL_BLOCKER -> {
                val active = ReelBlocker(isActive = true, config = ReelBlockerConfig())
                GateCase(
                    seed = { it.copy(reelBlockerConfig = active) },
                    weaken = { it.updateReelBlockerConfig(active.copy(isActive = false)) },
                    value = { it.reelBlockerConfig }
                )
            }
            GatedSettingsField.KEYWORD_BLOCKER -> GateCase(
                seed = { it.copy(keywordBlockerConfig = KeywordBlocker(isActive = true)) },
                weaken = { it.updateKeywordBlockerConfig { config -> config.copy(isActive = false) } },
                value = { it.keywordBlockerConfig }
            )
            GatedSettingsField.REEL_COUNTER -> GateCase(
                seed = { it.copy(isReelCounterOn = true) },
                weaken = { it.updateReelCounterState(false) },
                value = { it.isReelCounterOn }
            )
            GatedSettingsField.GRAYSCALE_GROUPS -> GateCase(
                seed = {
                    it.copy(
                        grayscaleGroups = listOf(
                            GrayscaleGroup(
                                groupId = "gray",
                                groupName = "Gray",
                                packages = hashSetOf("com.example.gray"),
                                isActive = true
                            )
                        )
                    )
                },
                weaken = { it.updateGrayscaleGroups(emptyList()) },
                value = { it.grayscaleGroups }
            )
            GatedSettingsField.MINDFUL_MESSAGES -> GateCase(
                seed = { it.copy(mindfulMessageConfig = MindfulMessageConfig(isActive = true)) },
                weaken = { it.updateMindfulMessageConfig(MindfulMessageConfig(isActive = false)) },
                value = { it.mindfulMessageConfig }
            )
            GatedSettingsField.UI_HIDER -> GateCase(
                seed = { it.copy(uiHiderConfig = UiHiderConfig(isActive = true)) },
                weaken = { it.updateUiHiderConfig { config -> config.copy(isActive = false) } },
                value = { it.uiHiderConfig }
            )
            GatedSettingsField.APP_USAGE_TRACKING -> GateCase(
                seed = { it.copy(isAppUsageTrackingEnabled = true) },
                weaken = { it.updateAppUsageTrackingEnabled(false) },
                value = { it.isAppUsageTrackingEnabled }
            )
            GatedSettingsField.WEBSITE_USAGE_TRACKING -> GateCase(
                seed = { it.copy(isWebsiteUsageTrackingEnabled = true) },
                weaken = { it.updateWebsiteUsageTrackingEnabled(false) },
                value = { it.isWebsiteUsageTrackingEnabled }
            )
            // The delay setting itself: a shorter wait is a weaker restriction.
            GatedSettingsField.CHANGE_DELAY -> GateCase(
                seed = { it },
                weaken = { it.updateSettingsChangeDelay(true, DELAY_MINUTES / 2, false) },
                value = { it.settingsChangeDelayConfig2.isEnabled to it.settingsChangeDelayConfig2.delayMinutes }
            )
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val gson = Gson()
    private val store = DataStoreManager.getSettingsDataStore(context, gson)
    private lateinit var original: Settings

    @Before
    fun saveOriginalSettings() {
        original = runBlocking { store.data.first() }
    }

    @After
    fun restoreOriginalSettings() {
        runBlocking { store.updateData { original } }
    }

    @Test
    fun weakeningUpdateIsParkedBehindTheDelay() = runBlocking {
        val case = caseFor(field)
        store.updateData {
            case.seed(Settings()).copy(
                settingsChangeDelayConfig2 = SettingsChangeDelayConfig(
                    isEnabled = true,
                    delayMinutes = DELAY_MINUTES
                )
            )
        }
        val before = store.data.first()
        assertEquals(emptyList<Any>(), before.settingsChangeDelayConfig2.pendingChanges)

        case.weaken(DataStoreManager(context))

        val after = store.data.first()
        assertEquals(
            "${field.name}: the weaker value must not be stored while the delay is on",
            gson.toJson(case.value(before)),
            gson.toJson(case.value(after))
        )
        val pending = after.settingsChangeDelayConfig2.pendingChanges
        assertEquals(
            "${field.name}: exactly one pending change for this field",
            listOf(field.name),
            pending.map { it.field }
        )
        val change = pending.single()
        assertFalse("${field.name}: pending value is recorded", change.newValueJson.isBlank())
        assertEquals(
            "${field.name}: the change waits the configured delay",
            DELAY_MINUTES * 60_000L,
            change.appliesAtMs - change.requestedAtMs
        )
    }
}
