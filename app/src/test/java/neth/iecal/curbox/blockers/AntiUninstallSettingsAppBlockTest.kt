package neth.iecal.curbox.blockers

import android.view.accessibility.AccessibilityEvent
import neth.iecal.curbox.data.models.AntiUninstallConfig
import neth.iecal.curbox.data.models.AntiUninstallMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiUninstallSettingsAppBlockTest {
    private val on = AntiUninstallConfig(isEnabled = true, blockSettingsApp = true)
    private val packages = settingsAppPackages("com.maker.settings", OWN, LAUNCHER)

    @Test
    fun theSettingsAppThePhoneOpensIsBlockedToo() {
        assertEquals(setOf(AOSP, "com.maker.settings"), packages)
    }

    @Test
    fun anOddAnswerNeverAddsCurboxSystemUiChooserOrLauncher() {
        for (odd in listOf(OWN, LAUNCHER, "com.android.systemui", "android", null)) {
            assertEquals("resolved $odd", setOf(AOSP), settingsAppPackages(odd, OWN, LAUNCHER))
        }
    }

    @Test
    fun onlySettingsAppsAreBlocked() {
        assertTrue(blocks(on, AOSP))
        assertTrue(blocks(on, "com.maker.settings"))
        assertFalse(blocks(on, LAUNCHER))
        assertFalse(blocks(on, null))
    }

    @Test
    fun theOptionMustBeOnAndTheModeMustBePassword() {
        assertTrue(blocks(on, AOSP))
        assertFalse(blocks(on.copy(blockSettingsApp = false), AOSP))
        assertFalse(blocks(on.copy(mode = AntiUninstallMode.TIMED), AOSP))
        assertFalse(blocks(on.copy(mode = AntiUninstallMode.COOLDOWN), AOSP))
    }

    @Test
    fun aSettingsNotificationOrToastDoesNotCountAsOpeningSettings() {
        assertTrue(blocks(on, AOSP))
        assertFalse(blocks(on, AOSP, AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED))
    }

    private fun blocks(
        config: AntiUninstallConfig,
        packageName: String?,
        eventType: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    ) = blocksSettingsApp(config, packageName, eventType, packages)

    private companion object {
        const val AOSP = "com.android.settings"
        const val OWN = "neth.iecal.curbox"
        const val LAUNCHER = "com.maker.launcher"
    }
}
