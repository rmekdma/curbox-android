package neth.iecal.curbox.blockers

import android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT
import android.view.accessibility.AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
import android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
import android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.data.models.ManualFocusGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusModeSendsHomeTest {
    private val blocksGameAndLauncher = group(FocusBlockMode.BLOCK_SELECTED, GAME, LAUNCHER)
    private val allowsOnlyBook = group(FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED, BOOK)

    /** The event that opened the app can fall in the second after Home. Later ones must still count. */
    @Test
    fun aBlockedAppInUseIsSentHomeWithoutANewWindow() {
        assertTrue(sendsHome(blocksGameAndLauncher, GAME, TYPE_WINDOW_CONTENT_CHANGED))
        assertTrue(sendsHome(allowsOnlyBook, GAME, TYPE_WINDOW_CONTENT_CHANGED))
    }

    @Test
    fun aBlockedAppInTheBackgroundDoesNotInterruptTheAppInUse() {
        assertFalse(sendsHome(blocksGameAndLauncher, GAME, TYPE_NOTIFICATION_STATE_CHANGED))
        assertFalse(sendsHome(allowsOnlyBook, GAME, TYPE_ANNOUNCEMENT))
    }

    @Test
    fun theLauncherIsNeverSentHome() {
        assertFalse(sendsHome(blocksGameAndLauncher, LAUNCHER, TYPE_WINDOW_STATE_CHANGED))
        assertFalse(sendsHome(allowsOnlyBook, LAUNCHER, TYPE_WINDOW_STATE_CHANGED))
    }

    @Test
    fun aBlockedAppBesideTheAppInUseIsFound() {
        assertEquals(GAME, onScreen(blocksGameAndLauncher, BOOK, GAME))
        assertEquals(GAME, onScreen(allowsOnlyBook, BOOK, GAME))
        assertNull(onScreen(blocksGameAndLauncher, BOOK))
    }

    @Test
    fun curboxHomeAppsAndTheKeyboardAreNotSentAway() {
        assertNull(onScreen(allowsOnlyBook, CURBOX, LAUNCHER, KEYBOARD))
    }

    @Test
    fun theScreenIsCheckedWhenASessionStartsOrBlocksOtherApps() {
        assertTrue(focusModeBlocksOtherApps(null, blocksGameAndLauncher))
        assertTrue(focusModeBlocksOtherApps(blocksGameAndLauncher, group(FocusBlockMode.BLOCK_SELECTED, GAME)))
        assertTrue(focusModeBlocksOtherApps(blocksGameAndLauncher, group(FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED, GAME, LAUNCHER)))
        assertTrue(focusModeBlocksOtherApps(blocksGameAndLauncher, blocksGameAndLauncher.copy(groupId = "other")))
    }

    /** Settings are written all the time. A write that changes no blocked app must not press Home. */
    @Test
    fun anUnchangedSessionIsNotCheckedAgain() {
        val sameAgain = group(FocusBlockMode.BLOCK_SELECTED, LAUNCHER, GAME)

        assertFalse(focusModeBlocksOtherApps(blocksGameAndLauncher, sameAgain.copy(autoTurnOnDnd = true)))
    }

    private fun onScreen(group: ManualFocusGroup, vararg packages: String) =
        focusModeBlockedApp(group, setOf(LAUNCHER), setOf(CURBOX, KEYBOARD), packages.toList())

    private fun sendsHome(group: ManualFocusGroup, packageName: String, eventType: Int) =
        focusModeSendsHome(group, setOf(LAUNCHER), packageName, eventType)

    private fun group(mode: FocusBlockMode, vararg packages: String) =
        ManualFocusGroup(groupId = "focus", packages = hashSetOf(*packages), blockMode = mode)

    private companion object {
        const val GAME = "test.game"
        const val BOOK = "test.book"
        const val LAUNCHER = "test.launcher"
        const val CURBOX = "test.curbox"
        const val KEYBOARD = "test.keyboard"
    }
}
