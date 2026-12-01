package neth.iecal.curbox.ui.overlay

import android.view.KeyEvent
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
}
