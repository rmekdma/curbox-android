package neth.iecal.curbox.ui.overlay

import android.view.KeyEvent
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockOverlaySpecTest {
    @Test
    fun backIsSwallowedSoItCannotReachTheDeniedApp() {
        assertTrue(BlockOverlaySpec.consumesKey(KeyEvent.KEYCODE_BACK))
    }

    @Test
    fun volumeAndOtherKeysAreLeftToTheSystem() {
        listOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_APP_SWITCH,
            KeyEvent.KEYCODE_POWER
        ).forEach {
            assertFalse("key $it must not be swallowed", BlockOverlaySpec.consumesKey(it))
        }
    }

    @Test
    fun overlayHoldsFocusSoKeysDoNotFallThroughButDoesNotBlockTouchesOutsideItself() {
        val flags = BlockOverlaySpec.WINDOW_FLAGS
        assertEquals(
            "a non focusable overlay lets Back reach the app below",
            0,
            flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )
        assertEquals(
            "touches outside the overlay must reach the other split screen app",
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        )
        assertEquals(
            0,
            flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )
    }
}
