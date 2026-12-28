package neth.iecal.curbox.utils

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A temporary break ends by enforcement time. The device clock runs three hours behind it, as
 * after a child moved it back to stretch a break.
 */
class TemporaryBreakClockTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val dataStore = DataStoreManager(context)
    private lateinit var original: Settings
    private var enforcementNow = 0L

    @Before
    fun moveDeviceClockBack() {
        original = runBlocking { store.data.first() }
        enforcementNow = System.currentTimeMillis() + 3 * HOUR_MS
        var anchor: ClockAnchor? = null
        val clock = BootAnchoredClock({ enforcementNow }, { 0L }, { 1 }, object : ClockAnchorStore {
            override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
                decide(anchor)?.also { anchor = it }
        })
        clock.nowMs()
        EnforcementClock.installForTest(clock)
    }

    @After
    fun restoreOriginalSettings() {
        // Curbox.onCreate installed the real clock in this process.
        EnforcementClock.installForTest(null)
        EnforcementClock.init(context)
        runBlocking {
            // A restore run at the shifted time also ends real breaks that were not yet due.
            store.updateData {
                it.copy(
                    blockedAppGroups = original.blockedAppGroups,
                    keywordBlockerConfig = original.keywordBlockerConfig,
                    reelBlockerConfig = original.reelBlockerConfig
                )
            }
            // Also puts the restore job back to what the original settings need.
            dataStore.restoreDueTemporaryAppGroups()
        }
    }

    @Test
    fun aBreakThatIsOverOnlyByEnforcementTimeIsRestored() = runBlocking {
        store.updateData {
            it.copy(
                reelBlockerConfig = it.reelBlockerConfig.copy(
                    isActive = false,
                    temporarilyDisabledUntilMs = enforcementNow - 1_000L
                )
            )
        }

        dataStore.restoreDueTemporaryAppGroups()

        val reel = store.data.first().reelBlockerConfig
        assertTrue(reel.isActive)
        assertEquals(0L, reel.temporarilyDisabledUntilMs)
    }

    @Test
    fun aNewBreakEndsAfterItsDurationOfEnforcementTime() = runBlocking {
        assumeTrue(store.data.first().temporaryDisableAllowed)
        store.updateData {
            it.copy(
                reelBlockerConfig = it.reelBlockerConfig.copy(
                    isActive = true,
                    temporarilyDisabledUntilMs = 0L
                )
            )
        }

        assertTrue(dataStore.temporarilyDisableReelBlocker(10L))

        assertEquals(
            enforcementNow + 10 * 60_000L,
            store.data.first().reelBlockerConfig.temporarilyDisabledUntilMs
        )
    }

    private companion object {
        const val HOUR_MS = 60 * 60_000L
    }
}
