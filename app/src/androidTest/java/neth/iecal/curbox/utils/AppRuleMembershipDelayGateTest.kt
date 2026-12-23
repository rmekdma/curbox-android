package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AppGroupEditMode
import neth.iecal.curbox.data.models.AppGroupMembershipVersion
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * While the change delay is on, `DataStoreManager` must hold an app group edit that takes time
 * already used today out of a rule, even when the group's current app list only grows.
 */
class AppRuleMembershipDelayGateTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private lateinit var original: Settings

    @Before
    fun saveOriginalSettings() {
        original = runBlocking { store.data.first() }
    }

    @After
    fun restoreOriginalSettings() {
        runBlocking {
            store.updateData {
                it.copy(
                    settingsChangeDelayConfig2 = original.settingsChangeDelayConfig2,
                    antiUninstallConfig2 = original.antiUninstallConfig2,
                    appRuleSnapshot = original.appRuleSnapshot
                )
            }
        }
    }

    private val first = "curbox.test.first"
    private val second = "curbox.test.second"
    private val added = "curbox.test.added"
    private val groupId = "membership-delay-test"

    private val rule = AppRule(
        id = "membership-delay-test-rule",
        name = "Membership delay test",
        weekdays = (0..6).toSet(),
        scope = AppRuleScope.forGroup(groupId),
        timeRanges = listOf(AppRuleTimeRange(0, 0)),
        allowedMinutes = 30
    )

    private fun snapshot(apps: List<String>, history: List<AppGroupMembershipVersion>) = AppRuleSnapshot(
        listOf(AppRuleAppGroup(groupId, "Membership delay test", apps, history)),
        listOf(rule)
    )

    private fun useDayStartMs(settings: Settings): Long {
        val calculator = ConfigurableUseDayCalculator(resetTime = settings.useDayResetTime)
        return calculator.windowFor(calculator.idAt(System.currentTimeMillis())).first
    }

    /** Turns the delay on with a group that held [first] and [second] until earlier today. */
    private suspend fun seed(): Settings {
        store.updateData { current ->
            val start = useDayStartMs(current)
            val removedAt = start + (System.currentTimeMillis() - start) / 2
            current.copy(
                settingsChangeDelayConfig2 = SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 60),
                antiUninstallConfig2 = AntiUninstallConfig(isEnabled = false),
                appRuleSnapshot = snapshot(
                    listOf(first),
                    listOf(
                        AppGroupMembershipVersion(Long.MIN_VALUE, listOf(first, second)),
                        AppGroupMembershipVersion(removedAt, listOf(first))
                    )
                )
            )
        }
        return store.data.first()
    }

    private suspend fun liveSnapshotAndPendingFields() = store.data.first().let { settings ->
        settings.appRuleSnapshot to settings.settingsChangeDelayConfig2.pendingChanges.map { it.field }
    }

    @Test
    fun addingAnAppFromTheUseDayStartWaitsWhenItDropsTodaysEarlierApp() = runBlocking {
        val seeded = seed()
        // The editor changes only the current list and passes the stored history through.
        val edited = snapshot(listOf(first, added), seeded.appRuleSnapshot.appGroups.single().membershipHistory)

        DataStoreManager(context).updateAppRuleSnapshot(edited, AppGroupEditMode.CURRENT_USE_DAY_START)

        assertEquals(
            seeded.appRuleSnapshot to listOf(GatedSettingsField.APP_RULES.name),
            liveSnapshotAndPendingFields()
        )
    }

    @Test
    fun syncedHistoryThatDropsTodaysEarlierAppWaits() = runBlocking {
        val seeded = seed()
        val remote = seeded.copy(
            appRuleSnapshot = snapshot(
                listOf(first, added),
                listOf(
                    AppGroupMembershipVersion(Long.MIN_VALUE, listOf(first, second)),
                    AppGroupMembershipVersion(useDayStartMs(seeded), listOf(first, added))
                )
            )
        )

        DataStoreManager(context).updateFromSync(remote)

        assertEquals(
            seeded.appRuleSnapshot to listOf(GatedSettingsField.APP_RULES.name),
            liveSnapshotAndPendingFields()
        )
    }
}
