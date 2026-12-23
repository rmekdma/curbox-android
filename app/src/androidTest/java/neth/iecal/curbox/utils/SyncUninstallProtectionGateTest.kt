package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.GatedSettingsField
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.SettingsChangeDelayConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * While this device's change delay holds weaker changes back, `DataStoreManager.updateFromSync`
 * must not let another device switch off or replace this device's uninstall protection.
 */
class SyncUninstallProtectionGateTest {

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

    private val timeGate = SettingsChangeDelayConfig(isEnabled = true, delayMinutes = 60)
    private val tamperGate = SettingsChangeDelayConfig(
        isEnabled = false,
        delayMinutes = 0,
        requireTamperProtectionOff = true
    )
    private val noGate = SettingsChangeDelayConfig(isEnabled = false)

    // A known password, so a killed run does not leave the device locked with an unknown one.
    private val protectionOn = AntiUninstallConfig(
        isEnabled = true,
        mode = AntiUninstallMode.PASSWORD,
        passwordHash = AntiUninstallManager.hashPassword("curbox-test")
    )
    private val protectionOff = AntiUninstallConfig(isEnabled = false)

    /** Stores the local state and returns it as read back, so remotes can be built from it. */
    private suspend fun seed(
        delay: SettingsChangeDelayConfig,
        protection: AntiUninstallConfig,
        edit: (Settings) -> Settings = { it }
    ): Settings {
        store.updateData {
            edit(Settings()).copy(
                settingsChangeDelayConfig2 = delay,
                antiUninstallConfig2 = protection
            )
        }
        return store.data.first()
    }

    private suspend fun receive(remote: Settings): Settings {
        DataStoreManager(context).updateFromSync(remote)
        return store.data.first()
    }

    @Test
    fun remoteOffDoesNotReleaseTheChangesProtectionIsHoldingBack() = runBlocking {
        val local = seed(tamperGate, protectionOn) {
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
        }

        receive(local.copy(antiUninstallConfig2 = protectionOff, appRuleSnapshot = AppRuleSnapshot()))
        DataStoreManager(context).applyDuePendingChanges()
        val after = store.data.first()

        assertEquals(
            "the app rule must still be stored",
            listOf("rule" to true),
            after.appRuleSnapshot.appRules.map { it.id to it.isActive }
        )
        assertEquals(protectionOn, after.antiUninstallConfig2)
        assertTrue(
            "the empty snapshot must still be pending",
            after.settingsChangeDelayConfig2.pendingChanges
                .any { it.field == GatedSettingsField.APP_RULES.name }
        )
    }

    @Test
    fun remoteOffIsIgnoredWhileTheTimeDelayIsOn() = runBlocking {
        val local = seed(timeGate, protectionOn)

        val after = receive(local.copy(antiUninstallConfig2 = protectionOff))

        assertEquals(protectionOn, after.antiUninstallConfig2)
    }

    @Test
    fun remotePasswordIsIgnoredWhileAGateIsActive() = runBlocking {
        val local = seed(timeGate, protectionOn)

        val after = receive(
            local.copy(
                antiUninstallConfig2 = protectionOn.copy(
                    passwordHash = AntiUninstallManager.hashPassword("other-device")
                )
            )
        )

        assertEquals(protectionOn, after.antiUninstallConfig2)
    }

    @Test
    fun remoteOffAppliesWithoutAGate() = runBlocking {
        val local = seed(noGate, protectionOn.copy(unlockRequestedAtMs = 1234L))

        val after = receive(local.copy(antiUninstallConfig2 = protectionOff))

        // The unlock request time belongs to this device's clock and stays local.
        assertEquals(protectionOff.copy(unlockRequestedAtMs = 1234L), after.antiUninstallConfig2)
    }

    @Test
    fun remoteOnAppliesWhenLocalProtectionIsOff() = runBlocking {
        val local = seed(timeGate, protectionOff)

        val after = receive(local.copy(antiUninstallConfig2 = protectionOn))

        assertEquals(protectionOn, after.antiUninstallConfig2)
    }

    @Test
    fun stricterRemoteFieldStillAppliesAtOnce() = runBlocking {
        val local = seed(timeGate, protectionOn) { it.copy(isReelCounterOn = false) }

        val after = receive(local.copy(isReelCounterOn = true))

        assertTrue(after.isReelCounterOn)
        assertEquals(emptyList<Any>(), after.settingsChangeDelayConfig2.pendingChanges)
    }
}
