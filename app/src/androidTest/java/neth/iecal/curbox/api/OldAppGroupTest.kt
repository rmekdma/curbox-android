package neth.iecal.curbox.api

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppGroup
import neth.iecal.curbox.data.models.LegacyAppRuleMigration
import neth.iecal.curbox.data.models.ScheduledUsageConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Groups saved by version 4.0 or older must not be imported again over the current app rules. */
class OldAppGroupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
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
    fun turningOffAnOldGroupWithNoImportedGroupStoresNoPendingChange() = runBlocking {
        store.updateData {
            Settings(
                blockedAppGroups = listOf(
                    AppGroup(
                        id = "a",
                        name = "a",
                        selectedPackages = listOf("com.example.a"),
                        config = ScheduledUsageConfig(),
                        isActive = true
                    )
                ),
                appRuleMigrationVersion = LegacyAppRuleMigration.CURRENT_VERSION,
                settingsChangeDelayConfig2 = SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 60)
            )
        }

        val applied = CurboxApiCommands.runCommand(
            context,
            "SET_APP_BLOCKER_GROUP",
            Bundle().apply {
                putString(CurboxApiContract.ARG_TARGET, "a")
                putBoolean(CurboxApiContract.ARG_ENABLE, false)
            }
        )

        assertTrue(applied)
        assertEquals(emptyList<Any>(), store.data.first().settingsChangeDelayConfig2.pendingChanges)
    }

    @Test
    fun syncFromADeviceThatNeverImportedKeepsThisDeviceImported() = runBlocking {
        store.updateData { Settings(appRuleMigrationVersion = LegacyAppRuleMigration.CURRENT_VERSION) }

        DataStoreManager(context).updateFromSync(Settings(appRuleMigrationVersion = 0))

        assertEquals(LegacyAppRuleMigration.CURRENT_VERSION, store.data.first().appRuleMigrationVersion)
    }
}
