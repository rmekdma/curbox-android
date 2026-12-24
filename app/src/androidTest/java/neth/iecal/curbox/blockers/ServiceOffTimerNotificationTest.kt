package neth.iecal.curbox.blockers

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings.Secure
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.data.models.ManualFocusGroup
import neth.iecal.curbox.services.AppBlockerService
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Turning the blocking service off must leave no focus or short video timer notification, and the
 * turned off focus mode must not react to later changes.
 *
 * The focus tests add a focus group of their own that blocks no app and make it the running one,
 * then put those two settings back. No app is opened or suspended, and Do Not Disturb is only
 * recorded. Curbox's accessibility service must be off and Debug Curbox must be allowed to notify.
 */
@RunWith(AndroidJUnit4::class)
class ServiceOffTimerNotificationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val notifications = context.getSystemService(NotificationManager::class.java)

    @Before
    fun checkTheDevice() {
        val enabled = Secure.getString(context.contentResolver, Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        check(context.packageName + "/" !in enabled) { "turn the Curbox accessibility service off first: $enabled" }
        check(notifications.areNotificationsEnabled()) { "allow notifications for Debug Curbox first" }
        check(!timerNotificationShown()) { "a timer notification is already shown" }
    }

    @After
    fun dropTimerNotification() {
        notifications.cancel(TIMER_NOTIFICATION_ID)
    }

    @Test
    fun turningTheServiceOffRemovesTheFocusNotification() = withFocusBlocker { turnOff, _ ->
        startFocus(autoDnd = false)
        check(waitFor { timerNotificationShown() }) { "focus mode showed no timer notification" }

        turnOff()
        SystemClock.sleep(PAST_A_TICK_MS)

        assertFalse("focus timer notification after the service was turned off", timerNotificationShown())
    }

    @Test
    fun aFocusStartedAfterTheServiceIsOffIsNotAppliedByIt() = withFocusBlocker { turnOff, service ->
        startFocus(autoDnd = false)
        check(waitFor { timerNotificationShown() }) { "focus mode showed no timer notification" }
        turnOff()

        startFocus(autoDnd = true)
        SystemClock.sleep(PAST_A_TICK_MS)

        assertEquals("Do Not Disturb changes made by the turned off service", 0, service.dndSyncs)
    }

    @Test
    fun aRefreshedShortVideoTimerIsRemovedWhenTheServiceIsTurnedOff() {
        lateinit var service: RecordingService
        val blocker = ReelBlocker()
        onMain {
            service = RecordingService().apply { attach(context) }
            blocker.setupBlocker(service)
            blocker.setupReceivers()
        }
        var removed = false
        try {
            onMain { blocker.applyCooldown("serviceoff.video", SystemClock.uptimeMillis() + COOLDOWN_MS) }
            check(waitFor { timerNotificationShown() }) { "the cooldown showed no timer notification" }

            onMain {
                // What the refresh broadcast does.
                blocker.setupBlocker(service)
                blocker.removeReceivers()
                removed = true
            }
            SystemClock.sleep(PAST_A_TICK_MS)

            assertFalse("short video timer notification after the service was turned off", timerNotificationShown())
        } finally {
            if (!removed) onMain { blocker.removeReceivers() }
            // A timer that nothing holds ends only with its cooldown. Outwait it for the next test.
            waitFor(COOLDOWN_MS) { !timerNotificationShown() }
        }
    }

    /** [body] gets `turnOff`, which does what the service's shutdown does to focus mode. */
    private fun withFocusBlocker(body: (turnOff: () -> Unit, service: RecordingAppBlockerService) -> Unit) {
        val before = runBlocking { store.data.first() }
        lateinit var service: RecordingAppBlockerService
        lateinit var blocker: FocusModeBlocker
        // Removing twice would throw on the main thread and end the test process.
        var removed = false
        val turnOff = {
            if (!removed) {
                removed = true
                onMain { blocker.removeReceivers() }
            }
        }
        try {
            onMain {
                service = RecordingAppBlockerService().apply { attach(context) }
                blocker = FocusModeBlocker()
                blocker.setupFocusMode(service)
                blocker.setupReceivers()
            }
            try {
                body(turnOff, service)
            } finally {
                turnOff()
            }
        } finally {
            // A turned off blocker that still collects the settings stops its timer on this change.
            runBlocking {
                store.updateData {
                    it.copy(
                        manualFocusGroups = it.manualFocusGroups.filterNot { group -> group.groupName == GROUP_NAME },
                        activeManualFocusGroupId = before.activeManualFocusGroupId
                    )
                }
            }
            waitFor { !timerNotificationShown() }
        }
    }

    /** Starts a new focus session of a group that blocks nothing. */
    private fun startFocus(autoDnd: Boolean) {
        val group = ManualFocusGroup(
            groupId = UUID.randomUUID().toString(),
            groupName = GROUP_NAME,
            blockMode = FocusBlockMode.BLOCK_SELECTED,
            autoTurnOnDnd = autoDnd
        )
        runBlocking {
            store.updateData {
                it.copy(
                    manualFocusGroups = it.manualFocusGroups + group,
                    activeManualFocusGroupId = group.groupId to System.currentTimeMillis() + FOCUS_MS
                )
            }
        }
    }

    private fun timerNotificationShown() =
        notifications.activeNotifications.any { it.id == TIMER_NOTIFICATION_ID }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(timeoutMs: Long = 10_000L, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(100L)
        }
        return condition()
    }

    /** Services that are not connected. */
    private class RecordingService : BaseBlockingService() {
        fun attach(context: Context) = attachBaseContext(context)

        override fun startActivity(intent: Intent) = Unit
    }

    private class RecordingAppBlockerService : AppBlockerService() {
        @Volatile var dndSyncs = 0

        fun attach(context: Context) = attachBaseContext(context)

        override fun syncDndState() {
            dndSyncs++
        }
    }

    private companion object {
        const val GROUP_NAME = "serviceoff test focus"

        /** The id [neth.iecal.curbox.utils.TimerNotification] uses unless told otherwise. */
        const val TIMER_NOTIFICATION_ID = 1001
        const val FOCUS_MS = 60_000L
        const val COOLDOWN_MS = 15_000L

        /** A running timer posts again every second. */
        const val PAST_A_TICK_MS = 2_500L
    }
}
