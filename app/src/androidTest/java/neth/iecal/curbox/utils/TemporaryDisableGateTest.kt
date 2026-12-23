package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import neth.iecal.curbox.data.models.KeywordGroup
import neth.iecal.curbox.data.models.ScheduledUsageConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Turning a keyword group or the short video blocker off for a while weakens it, so
 * `DataStoreManager` must refuse it while the change delay is on or while uninstall protection
 * is holding weaker changes back.
 */
class TemporaryDisableGateTest {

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
                    keywordBlockerConfig = original.keywordBlockerConfig,
                    reelBlockerConfig = original.reelBlockerConfig
                )
            }
        }
    }

    private val tamperSwitchOnly = SettingsChangeDelayConfig(
        isEnabled = false,
        delayMinutes = 0,
        requireTamperProtectionOff = true
    )
    private val delayOnWithNoWait = SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 0)

    // A known password, so a killed run does not leave the device locked with an unknown one.
    private val protectionOn = AntiUninstallConfig(
        isEnabled = true,
        mode = AntiUninstallMode.PASSWORD,
        passwordHash = AntiUninstallManager.hashPassword("curbox-test")
    )
    private val protectionOff = AntiUninstallConfig(isEnabled = false)

    private val groupId = "temporary-disable-test"

    private suspend fun seed(delay: SettingsChangeDelayConfig, protection: AntiUninstallConfig) {
        store.updateData {
            it.copy(
                settingsChangeDelayConfig2 = delay,
                antiUninstallConfig2 = protection,
                keywordBlockerConfig = it.keywordBlockerConfig.copy(
                    keywordGroups = it.keywordBlockerConfig.keywordGroups
                        .filterNot { group -> group.id == groupId } + KeywordGroup(
                        id = groupId,
                        name = "Temporary disable test",
                        config = ScheduledUsageConfig(),
                        isActive = true
                    )
                ),
                reelBlockerConfig = it.reelBlockerConfig.copy(
                    isActive = true,
                    temporarilyDisabledUntilMs = 0L
                )
            )
        }
    }

    // "Until turned on again" schedules no restore job on the device.
    private suspend fun disableKeywordGroup() = DataStoreManager(context)
        .temporarilyDisableKeywordGroup(groupId, TemporaryDisableDialog.UNTIL_MANUALLY_ENABLED)

    private suspend fun disableReelBlocker() = DataStoreManager(context)
        .temporarilyDisableReelBlocker(TemporaryDisableDialog.UNTIL_MANUALLY_ENABLED)

    private suspend fun keywordGroupState() = store.data.first().keywordBlockerConfig.keywordGroups
        .single { it.id == groupId }
        .let { it.isActive to it.temporarilyDisabledUntilMs }

    private suspend fun reelBlockerState() = store.data.first().reelBlockerConfig
        .let { it.isActive to it.temporarilyDisabledUntilMs }

    private val stillOn = true to 0L
    private val offUntilTurnedOn = false to TemporaryDisableDialog.UNTIL_MANUALLY_ENABLED

    @Test
    fun uninstallProtectionRefusesKeywordGroupTemporaryDisable() = runBlocking {
        seed(tamperSwitchOnly, protectionOn)

        val changed = disableKeywordGroup()

        assertEquals(false to stillOn, changed to keywordGroupState())
    }

    @Test
    fun uninstallProtectionRefusesReelBlockerTemporaryDisable() = runBlocking {
        seed(tamperSwitchOnly, protectionOn)

        val changed = disableReelBlocker()

        assertEquals(false to stillOn, changed to reelBlockerState())
    }

    @Test
    fun changeDelayWithNoWaitStillRefusesTemporaryDisable() = runBlocking {
        seed(delayOnWithNoWait, protectionOff)

        val changed = disableKeywordGroup() to disableReelBlocker()

        assertEquals(false to false, changed)
        assertEquals(stillOn to stillOn, keywordGroupState() to reelBlockerState())
    }

    @Test
    fun temporaryDisableWorksWhileUninstallProtectionIsOff() = runBlocking {
        seed(tamperSwitchOnly, protectionOff)

        val changed = disableKeywordGroup() to disableReelBlocker()

        assertEquals(true to true, changed)
        assertEquals(offUntilTurnedOn to offUntilTurnedOn, keywordGroupState() to reelBlockerState())
    }
}
