package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A delayed settings change lands when its wait is over and not before.
 *
 * [DataStoreManager] owns one file for the whole process, so this writes the installed debug app's
 * settings. They are saved first and put back afterwards, as [SettingsChangeDelayGateTest] does.
 */
class DuePendingSettingsChangeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val dataStore = DataStoreManager(context)
    private lateinit var original: Settings

    @Before
    fun askForTwoWeakerSettingsWhileTheDelayIsOn() {
        original = runBlocking { store.data.first() }
        runBlocking {
            store.updateData {
                Settings(
                    isReelCounterOn = true,
                    isWebsiteUsageTrackingEnabled = true,
                    settingsChangeDelayConfig2 = SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 60)
                )
            }
            dataStore.updateReelCounterState(false)
            dataStore.updateWebsiteUsageTrackingEnabled(false)
        }
    }

    @After
    fun restoreOriginalSettings() {
        if (::original.isInitialized) runBlocking { store.updateData { original } }
    }

    @Test
    fun aChangeThatIsStillWaitingIsNotApplied() = runBlocking {
        dataStore.applyDuePendingChanges()

        val after = store.data.first()
        assertTrue(after.isReelCounterOn)
        assertTrue(after.isWebsiteUsageTrackingEnabled)
        assertEquals(
            listOf(GatedSettingsField.REEL_COUNTER.name, GatedSettingsField.WEBSITE_USAGE_TRACKING.name),
            after.settingsChangeDelayConfig2.pendingChanges.map { it.field }
        )
    }

    @Test
    fun onlyTheChangeWhoseWaitIsOverIsApplied() = runBlocking {
        // The wait cannot be sat out in a test, so move one end time into the past.
        store.updateData { current ->
            val delay = current.settingsChangeDelayConfig2
            current.copy(
                settingsChangeDelayConfig2 = delay.copy(
                    pendingChanges = delay.pendingChanges.map {
                        if (it.field == GatedSettingsField.REEL_COUNTER.name) {
                            it.copy(appliesAtMs = System.currentTimeMillis() - 1_000L)
                        } else {
                            it
                        }
                    }
                )
            )
        }

        dataStore.applyDuePendingChanges()

        val after = store.data.first()
        assertFalse(after.isReelCounterOn)
        assertTrue(after.isWebsiteUsageTrackingEnabled)
        assertEquals(
            listOf(GatedSettingsField.WEBSITE_USAGE_TRACKING.name),
            after.settingsChangeDelayConfig2.pendingChanges.map { it.field }
        )
    }
}
