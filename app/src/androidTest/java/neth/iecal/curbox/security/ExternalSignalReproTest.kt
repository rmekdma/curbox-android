package neth.iecal.curbox.security

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.blockers.KeywordBlocker
import neth.iecal.curbox.blockers.ReelBlocker
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import neth.iecal.curbox.data.models.AppUsageConfig
import neth.iecal.curbox.data.models.KeywordGroup
import neth.iecal.curbox.data.models.ManualFocusGroup
import neth.iecal.curbox.data.models.ReelBlockerConfig
import neth.iecal.curbox.data.models.ScheduledUsageConfig
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.ui.activity.WarningActivity
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.TimeTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import neth.iecal.curbox.data.models.ReelBlocker as ReelBlockerSettings

/**
 * Another app must not be able to lift a Curbox restriction.
 *
 * The "other app" here is the adb shell (uid 2000), reached through UiAutomation, because an
 * instrumented test otherwise runs with the app's own uid. The shell holds permissions that an
 * ordinary app does not, so this only stands for an ordinary app where the component asks for no
 * permission. None of the registrations and manifest entries used here asks for one.
 *
 * The tests write the debug app's settings, website rows and focus state, and put them back.
 */
class ExternalSignalReproTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val dataStore = DataStoreManager(context)

    @Before
    fun requireNoChangeDelay() {
        check(!settings().settingsChangeDelayConfig2.isEnabled) {
            "turn the settings change delay off: the test could not put the settings back"
        }
    }

    /** Proves that the sender used below tells an open receiver from a closed one. */
    @Test
    fun shellBroadcastReachesOnlyAnExportedReceiver() {
        val action = "${context.packageName}.test.EXTERNAL_SENDER_CONTROL"
        val exportedReached = CountDownLatch(1)
        val closedReached = CountDownLatch(1)
        val exported = latchReceiver(exportedReached)
        val closed = latchReceiver(closedReached)
        ContextCompat.registerReceiver(context, exported, IntentFilter(action), ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(context, closed, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            shellBroadcast(action)
            check(exportedReached.await(5, TimeUnit.SECONDS)) { "the shell broadcast reached no receiver" }
            assertFalse(
                "a shell broadcast reached a NOT_EXPORTED receiver on SDK ${Build.VERSION.SDK_INT}",
                closedReached.await(2, TimeUnit.SECONDS)
            )
        } finally {
            context.unregisterReceiver(exported)
            context.unregisterReceiver(closed)
        }
    }

    @Test
    fun anotherAppCannotLiftTheReelBlock() = withReelBlock { blocker, service, packageName ->
        shellBroadcast(
            ReelBlocker.INTENT_ACTION_REFRESH_REEL_BLOCKER_COOLDOWN,
            "--es result_id $packageName --el selected_time $LIFT_MS"
        )
        assertEquals(
            "reel block screen after another app's cooldown broadcast (SDK ${Build.VERSION.SDK_INT})",
            true,
            reelWarningShown(blocker, service, packageName)
        )
    }

    @Test
    fun theAppsOwnCooldownStillLiftsTheReelBlock() = withReelBlock { blocker, service, packageName ->
        sendAsApp(ReelBlocker.INTENT_ACTION_REFRESH_REEL_BLOCKER_COOLDOWN, packageName)
        assertEquals(
            "reel block screen after the app's own cooldown broadcast",
            false,
            reelWarningShown(blocker, service, packageName)
        )
    }

    /** The sender needs the group id, a random UUID. The test knows it; another app must learn it. */
    @Test
    fun anotherAppCannotLiftTheKeywordBlock() = withKeywordBlock { service, groupId, visit ->
        shellBroadcast(
            KeywordBlocker.INTENT_ACTION_REFRESH_KEYWORD_BLOCKER_COOLDOWN,
            "--es result_id $groupId --el selected_time $LIFT_MS"
        )
        assertEquals(
            "keyword block screen after another app's cooldown broadcast (SDK ${Build.VERSION.SDK_INT})",
            true,
            visit()
        )
    }

    @Test
    fun theAppsOwnCooldownStillLiftsTheKeywordBlock() = withKeywordBlock { _, groupId, visit ->
        sendAsApp(KeywordBlocker.INTENT_ACTION_REFRESH_KEYWORD_BLOCKER_COOLDOWN, groupId)
        assertEquals("keyword block screen after the app's own cooldown broadcast", false, visit())
    }

    @Test
    fun anotherAppCannotEndAFocusSession() {
        val before = settings()
        check(before.activeManualFocusGroupId.first == null) { "end the running focus session first" }
        val group = ManualFocusGroup(groupName = "fu01", exitable = true)
        try {
            runBlocking {
                dataStore.updateManualFocusGroups(before.manualFocusGroups + group)
                dataStore.setManualFocusStateToActive(group.groupId, LIFT_MS)
            }
            check(settings().activeManualFocusGroupId.first == group.groupId) { "focus did not start" }

            // The same activity an NFC tag opens, started with no tag at all.
            val output = shell(
                "am start -W -n ${context.packageName}/neth.iecal.curbox.nfc.NfcTriggerActivity " +
                    "-d curbox://focus/stop"
            )

            val ended = waitFor(5_000L) { settings().activeManualFocusGroupId.first == null }
            assertFalse("another app ended the focus session. am start said: $output", ended)
        } finally {
            runBlocking {
                dataStore.setManualFocusStateToInactive()
                dataStore.updateManualFocusGroups(before.manualFocusGroups)
            }
        }
    }

    private fun withReelBlock(body: (ReelBlocker, RecordingService, String) -> Unit) {
        val before = settings().reelBlockerConfig
        // No allowed time at all, so every reel is blocked.
        runBlocking {
            dataStore.updateReelBlockerConfig(
                ReelBlockerSettings(isActive = true, config = ReelBlockerConfig())
            )
        }
        val service = recordingService()
        val blocker = ReelBlocker()
        // A made up app, so a real blocker on the device is not touched.
        val packageName = "fu01.reels.${UUID.randomUUID().toString().take(8)}"
        try {
            onMain {
                blocker.setupBlocker(service)
                blocker.setupReceivers()
            }
            check(waitFor(10_000L) { reelWarningShown(blocker, service, packageName) }) {
                "the reel block never fired, so there is nothing to lift"
            }
            body(blocker, service, packageName)
        } finally {
            onMain { blocker.removeReceivers() }
            runBlocking { dataStore.updateReelBlockerConfig(before) }
        }
    }

    private fun reelWarningShown(blocker: ReelBlocker, service: RecordingService, packageName: String): Boolean {
        val count = service.warnings.size
        val event = AccessibilityFrameworkTestObjects.createEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        event.packageName = packageName
        onMain {
            // The blocker waits 3 seconds between two screens.
            service.lastBackPressTimeStamp = 0L
            blocker.doViewBlockerCheck(event, "reel")
        }
        AccessibilityFrameworkTestObjects.releaseEvent(event)
        return service.warnings.size > count
    }

    /** [body] gets a visit to a new blocked page that returns whether the block screen came. */
    private fun withKeywordBlock(body: (RecordingService, String, () -> Boolean) -> Unit) {
        val before = settings().keywordBlockerConfig
        val word = "fu01-${UUID.randomUUID().toString().take(8)}"
        val group = KeywordGroup(
            id = UUID.randomUUID().toString(),
            name = "fu01",
            selectedKeywords = listOf(word),
            config = ScheduledUsageConfig(usage = AppUsageConfig(uniformLimit = 0L)),
            isActive = true
        )
        runBlocking {
            dataStore.updateKeywordBlockerConfig {
                it.copy(isActive = true, keywordGroups = it.keywordGroups + group)
            }
        }
        val service = recordingService()
        val blocker = KeywordBlocker()
        val dao = AppDatabase.getInstance(context).websiteStatsDao()
        var page = 0
        val visit = {
            val count = service.warnings.size
            // A new page each time: the blocker ignores a repeat of the page it just blocked.
            val url = "$word.invalid/${page++}"
            runBlocking {
                dao.upsert(
                    WebsiteStatsEntity(
                        date = TimeTools.getCurrentDate(),
                        packageName = "fu01.browser",
                        urlIdentifier = url,
                        domain = "$word.invalid",
                        lastVisited = System.currentTimeMillis()
                    )
                )
            }
            waitFor(4_000L) { service.warnings.size > count }
        }
        try {
            onMain {
                blocker.setupBlocker(service)
                blocker.setupReceivers()
            }
            check((1..3).any { visit() }) { "the keyword block never fired, so there is nothing to lift" }
            body(service, group.id, visit)
        } finally {
            onMain { blocker.removeReceivers() }
            context.getSharedPreferences("keyword_blocker_prefs", Context.MODE_PRIVATE).edit()
                .remove("cooldown_${group.id}")
                .remove("cooldown_keys")
                .commit()
            runBlocking { dataStore.updateKeywordBlockerConfig { before } }
        }
    }

    /** Sends the cooldown the way the warning screen does, and waits until it was handled. */
    private fun sendAsApp(action: String, resultId: String) {
        val handled = CountDownLatch(1)
        context.sendOrderedBroadcast(
            Intent(action)
                .setPackage(context.packageName)
                .putExtra("result_id", resultId)
                .putExtra("selected_time", LIFT_MS),
            null,
            latchReceiver(handled),
            Handler(Looper.getMainLooper()),
            0,
            null,
            null
        )
        check(handled.await(10, TimeUnit.SECONDS)) { "the app's own broadcast was not delivered" }
    }

    private fun shellBroadcast(action: String, extras: String = "") {
        val output = shell("am broadcast -a $action -p ${context.packageName} $extras")
        check(output.contains("Broadcast completed")) { "am broadcast failed: $output" }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }

    private fun latchReceiver(latch: CountDownLatch) = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = latch.countDown()
    }

    private fun recordingService(): RecordingService {
        lateinit var service: RecordingService
        onMain { service = RecordingService().apply { attach(context) } }
        return service
    }

    private fun settings(): Settings = runBlocking { dataStore.settings.first() }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(100L)
        }
        return condition()
    }

    /** A service that is not connected. It records the block screens and opens none. */
    private class RecordingService : BaseBlockingService() {
        val warnings = CopyOnWriteArrayList<Intent>()

        fun attach(context: Context) = attachBaseContext(context)

        override fun startActivity(intent: Intent) {
            if (intent.component?.className == WarningActivity::class.java.name) warnings += intent
        }
    }

    private companion object {
        const val LIFT_MS = 600_000L
    }
}
