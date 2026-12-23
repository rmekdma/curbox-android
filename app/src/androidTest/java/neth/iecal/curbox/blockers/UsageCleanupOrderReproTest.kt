package neth.iecal.curbox.blockers

import android.content.Intent
import android.os.SystemClock
import android.provider.Settings.Secure
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.RoomCurrentUseDaySessionRepository
import neth.iecal.curbox.data.db.RoomUsageResetRepository
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.trackers.AppUsageTracker
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * Usage records must outlive whoever still needs them (follow-up tickets 08 and 09). Each test
 * stores a state, then lets production decide the order and the time. The only input a test adds
 * is when the settlement alarm arrives. An [IllegalStateException] means the setup did not hold,
 * an [AssertionError] means the records were lost too early.
 *
 * Session records live in an in memory database. Settings have no test store, because
 * [DataStoreManager] owns one file for the whole process, so the user's settings are saved first
 * and put back afterwards. A killed test process leaves the test settings behind. Curbox's
 * accessibility service must be off, or its process would settle the same settings.
 *
 * The clock dependent tests take up to about two and a half minutes each.
 */
@RunWith(AndroidJUnit4::class)
class UsageCleanupOrderReproTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private lateinit var original: Settings
    private val cleanups = ArrayList<() -> Unit>()

    @Before
    fun saveSettings() {
        val enabled = Secure.getString(
            context.contentResolver,
            Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        check(context.packageName + "/" !in enabled) {
            "turn the Curbox accessibility service off first: $enabled"
        }
        original = runBlocking { store.data.first() }
    }

    @After
    fun restoreSettings() {
        cleanups.asReversed().forEach { runCatching(it) }
        // Not set when the check in saveSettings failed. Nothing was changed then.
        if (::original.isInitialized) runBlocking { store.updateData { original } }
    }

    /** Ticket 09, time lost: the service was off over the reset and starts the next day. */
    @Test
    fun unusedExtraTimeRollsOverWhenTheServiceStartsTheNextDay() {
        assumeMidnightIsFarEnough()
        val records = records()
        plantAnUnsettledYesterday(records)

        startServiceFeatures(records, FakeWakeScheduler(System.currentTimeMillis()))
        awaitSettlementInto(today())

        assertEquals(
            "10 saved plus 18 unused of yesterday's 30 extra minutes",
            28L to today(),
            storedPool()
        )
    }

    /** Control for the test above: the same stored state, settled with nothing running before. */
    @Test
    fun theSameStoredStateSettlesToTwentyEightWithoutAServiceStart() {
        assumeMidnightIsFarEnough()
        val records = records()
        plantAnUnsettledYesterday(records)

        val result = runBlocking {
            AppRuleRolloverCoordinator(DataStoreManager(context), records.sessions)
                .reconcileSettlement()
        }
        check(result.committed) { "the settlement was not stored" }

        assertEquals(28L to today(), storedPool())
    }

    /**
     * Ticket 08: the reset time moves to later while the service runs. The second tracker is the
     * control. It starts with the later time and shares the wait.
     */
    @Test
    fun laterResetTimeKeepsTodaysUsagePastTheOldResetTime() {
        assumeClockAllowsAResetAheadToday()
        awaitEarlyPartOfAMinute()
        val oldReset = nextMinute()
        val newReset = oldReset.plusHours(3)
        // Before either reset time, the settings call yesterday's date the current use day.
        val useDay = yesterday()
        seed(Settings(useDayResetHour = oldReset.hour, useDayResetMinute = oldReset.minute))
        val records = records()
        val controlRecords = records()

        val tracker = startTracker(records)
        onMain { tracker.handoffForegroundOwnershipToDecisionWorker() }
        val setupUptime = SystemClock.uptimeMillis()
        runBlocking {
            DataStoreManager(context).updateUseDayResetTime(newReset.hour, newReset.minute)
        }
        val generation = storedSettings().useDayGenerationStartedAtMs
        check(generation > 0L) { "the reset time change started no new generation" }

        plantTwelveMinutes(records, useDay, System.currentTimeMillis() - TWELVE_MINUTES_MS, generation)
        plantTwelveMinutes(controlRecords, useDay, System.currentTimeMillis() - TWELVE_MINUTES_MS, generation)
        val control = startTracker(controlRecords)
        onMain { control.handoffForegroundOwnershipToDecisionWorker() }
        val controlSetupUptime = SystemClock.uptimeMillis()
        check(System.currentTimeMillis() < millis(oldReset)) { "the old reset time already passed" }
        check(usedMillis(records, useDay, generation) == TWELVE_MINUTES_MS) { "no usage planted" }

        awaitPast(millis(oldReset), maxOf(setupUptime, controlSetupUptime))
        check(System.currentTimeMillis() < millis(newReset)) { "the new reset time passed" }

        assertEquals(
            "control: a tracker that started with the later time",
            TWELVE_MINUTES_MS,
            usedMillis(controlRecords, useDay, generation)
        )
        assertEquals(
            "today's usage after the old reset time passed",
            TWELVE_MINUTES_MS,
            usedMillis(records, useDay, generation)
        )
    }

    /** Ticket 09, time grows: the device slept over the reset and the alarm came late. */
    @Test
    fun usedExtraTimeDoesNotRollOverWhenTheSettlementAlarmIsLate() {
        val run = startRunningServiceBeforeAReset()

        awaitPast(millis(run.reset), run.trackerSetupUptime)
        check(storedPool() == 10L to yesterday()) { "settled before the alarm: ${storedPool()}" }
        deliverSettlementAlarm(run)
        awaitSettlementInto(today())

        assertEquals(
            "10 saved plus 18 unused of the 30 extra minutes",
            28L to today(),
            storedPool()
        )
    }

    /** Control for the test above: the alarm arrives before the first cleanup heartbeat. */
    @Test
    fun usedExtraTimeDoesNotRollOverWhenTheSettlementAlarmIsOnTime() {
        val run = startRunningServiceBeforeAReset()

        awaitWallClock(millis(run.reset) + SHORT_AFTER_RESET_MS)
        check(SystemClock.uptimeMillis() - run.trackerSetupUptime < BEFORE_HEARTBEAT_MS) {
            "the cleanup heartbeat may have run already"
        }
        check(usedMillis(run.records, yesterday(), 0L) == TWELVE_MINUTES_MS) {
            "the usage record was already removed"
        }
        check(storedPool() == 10L to yesterday()) { "settled before the alarm: ${storedPool()}" }
        deliverSettlementAlarm(run)
        awaitSettlementInto(today())
        check(SystemClock.uptimeMillis() - run.trackerSetupUptime < BEFORE_HEARTBEAT_MS) {
            "the cleanup heartbeat may have run before the settlement"
        }

        assertEquals(28L to today(), storedPool())
    }

    private class Records(
        val sessions: RoomCurrentUseDaySessionRepository,
        val usageReset: RoomUsageResetRepository
    )

    private class RunningService(
        val records: Records,
        val scheduler: FakeWakeScheduler,
        val reset: LocalDateTime,
        val trackerSetupUptime: Long
    )

    private fun records(): Records {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        cleanups += { database.close() }
        return Records(
            RoomCurrentUseDaySessionRepository(
                database.foregroundSessionDao(),
                database.foregroundLaunchDao(),
                database.appUsageDao(),
                database
            ),
            RoomUsageResetRepository(database)
        )
    }

    /** Yesterday got 30 extra minutes and used 12. Nothing has settled it, and 10 are saved. */
    private fun plantAnUnsettledYesterday(records: Records) {
        val noonYesterday = millis(LocalDate.now().minusDays(1).atTime(12, 0))
        seed(rolloverSettings(reset = LocalTime.MIDNIGHT, grantedAtMs = noonYesterday))
        plantTwelveMinutes(records, yesterday(), noonYesterday + 60_000L, 0L)
        check(usedMillis(records, yesterday(), 0L) == TWELVE_MINUTES_MS) { "no usage planted" }
        check(storedPool() == 10L to yesterday()) { "no pool planted: ${storedPool()}" }
    }

    /**
     * Starts both service features while yesterday's use day is still running, with the reset
     * time less than a minute ahead.
     */
    private fun startRunningServiceBeforeAReset(): RunningService {
        assumeClockAllowsAResetAheadToday()
        awaitEarlyPartOfAMinute()
        val reset = nextMinute()
        val records = records()
        val now = System.currentTimeMillis()
        seed(rolloverSettings(reset = reset.toLocalTime(), grantedAtMs = now - 3_600_000L))
        plantTwelveMinutes(records, yesterday(), now - 1_800_000L, 0L)

        val scheduler = FakeWakeScheduler(System.currentTimeMillis(), SystemClock.elapsedRealtime())
        val trackerSetupUptime = startServiceFeatures(records, scheduler)

        check(System.currentTimeMillis() < millis(reset)) { "the reset time already passed" }
        check(usedMillis(records, yesterday(), 0L) == TWELVE_MINUTES_MS) { "no usage planted" }
        check(storedPool() == 10L to yesterday()) { "the pool before the reset: ${storedPool()}" }
        check(
            scheduler.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)?.dueAtWallClockMs ==
                millis(reset)
        ) { "no settlement alarm was set for the reset time" }
        return RunningService(records, scheduler, reset, trackerSetupUptime)
    }

    private fun startTracker(records: Records): AppUsageTracker {
        val service = recordingService()
        val tracker = AppUsageTracker().apply {
            sessionRepositoryOverrideForTesting = { records.sessions }
        }
        onMain { tracker.setup(service) }
        cleanups += { onMain { tracker.onDestroy() } }
        return tracker
    }

    /**
     * Starts the two features in the order of AppBlockerService.onServiceConnected and
     * onAppRuleBlockerReady. Only the records, the alarm and the screen are replaced. The screen
     * shows no app, so the blocker writes no session of its own.
     * Returns the uptime right after the tracker started its cleanup heartbeat.
     */
    private fun startServiceFeatures(records: Records, scheduler: FakeWakeScheduler): Long {
        val service = recordingService()
        val tracker = AppUsageTracker().apply {
            sessionRepositoryOverrideForTesting = { records.sessions }
        }
        val blocker = AppRuleBlocker(
            depsFactory = { host, depsContext ->
                DefaultAppRuleDepsFactory.create(host, depsContext).copy(
                    sessionRepository = records.sessions,
                    usageResetRepository = records.usageReset,
                    rolloverCoordinator = AppRuleRolloverCoordinator(
                        dataStoreManager = host.dataStoreManager,
                        sessionRepository = records.sessions,
                        wallClockMs = depsContext.rolloverWallClockMs,
                        onNonFatalError = depsContext.onNonFatalError
                    ),
                    foregroundObservationSource = emptyScreen(),
                    newBlockOverlayWindows = { _, _, _ -> RecordingBlockOverlayWindows() },
                    effects = NoScreenEffects,
                    newWakeScheduler = { scheduler }
                )
            }
        )
        var trackerSetupUptime = 0L
        var readyFailure: Throwable? = null
        onMain {
            tracker.setup(service)
            trackerSetupUptime = SystemClock.uptimeMillis()
            blocker.setup(service, onReady = {
                readyFailure = runCatching {
                    tracker.handoffForegroundOwnershipToDecisionWorker(
                        onUsageReset = blocker::submitUsageReset
                    )
                    blocker.setupReceivers()
                    blocker.triggerSettlementCatchup()
                }.exceptionOrNull()
            })
        }
        cleanups += { onMain { tracker.onDestroy() } }
        cleanups += { onMain { blocker.onDestroy() } }
        awaitReady(blocker)
        check(readyFailure == null) { "the ready work failed: $readyFailure" }
        return trackerSetupUptime
    }

    private fun recordingService() = RecordingService().also { it.attach(context) }

    private fun emptyScreen() = SnapshotForegroundObservation(
        activeWindow = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
        applicationWindows = {
            AppRuleBlocker.ApplicationWindowSnapshot(
                packages = emptySet(),
                hasApplicationWindow = false,
                hasUnknownApplicationWindow = false
            )
        },
        displayState = { DisplayState.UNLOCKED }
    ).source

    private fun deliverSettlementAlarm(run: RunningService) = onMain {
        check(run.scheduler.triggerWake(AppRuleBlocker.SETTLEMENT_WAKE_KEY)) {
            "no settlement alarm to deliver"
        }
    }

    private fun rolloverSettings(reset: LocalTime, grantedAtMs: Long) = Settings(
        useDayResetHour = reset.hour,
        useDayResetMinute = reset.minute,
        appRuleSnapshot = AppRuleSnapshot(
            appGroups = listOf(
                AppRuleAppGroup(id = GROUP, name = "Games", selectedPackages = listOf(PACKAGE))
            ),
            appRules = listOf(
                AppRule(
                    id = RULE,
                    name = "Games rule",
                    scope = AppRuleScope.forGroup(GROUP),
                    allowedMinutes = 0L,
                    rolloverEnabled = true,
                    // Tomorrow's weekday, so yesterday and today both save unused time.
                    unlockDays = setOf((LocalDate.now().dayOfWeek.value + 1) % 7)
                )
            )
        ),
        appRuleOverrideState = AppRuleOverrideState(
            useDayId = yesterday(),
            grants = listOf(
                AppRuleGuardianGrant(
                    ruleId = RULE,
                    useDayId = yesterday(),
                    grantedAtMs = grantedAtMs,
                    grantedMillis = 30 * 60_000L
                )
            )
        ),
        appRuleRolloverState = AppRuleRolloverState(
            pools = mapOf(RULE to RuleRolloverPool(RULE, 10L, yesterday()))
        )
    )

    private fun seed(settings: Settings) {
        runBlocking { store.updateData { settings } }
    }

    private fun storedSettings(): Settings = runBlocking { store.data.first() }

    private fun storedPool(): Pair<Long, String> {
        val pool = storedSettings().appRuleRolloverState.pools[RULE]
        return (pool?.accumulatedMinutes ?: -1L) to pool?.lastSettledUseDayId.orEmpty()
    }

    private fun plantTwelveMinutes(
        records: Records,
        useDayId: String,
        startedAtMs: Long,
        generation: Long
    ) = runBlocking {
        val id = records.sessions.startSessionAtGeneration(
            useDayId,
            PACKAGE,
            startedAtMs,
            generation,
            statisticsTracked = true
        )
        records.sessions.finishSession(id, startedAtMs + TWELVE_MINUTES_MS)
    }

    private fun usedMillis(records: Records, useDayId: String, generation: Long): Long = runBlocking {
        records.sessions.sessionsForUseDay(useDayId, generation)
            .filter { it.packageName == PACKAGE }
            .sumOf { checkNotNull(it.endedAtMs) - it.startedAtMs }
    }

    private fun today() = LocalDate.now().toString()

    private fun yesterday() = LocalDate.now().minusDays(1).toString()

    private fun millis(time: LocalDateTime) =
        time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun nextMinute() = LocalDateTime.now().truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)

    private fun assumeMidnightIsFarEnough() = assumeTrue(
        "skipped near midnight: the calendar date would change during the test",
        LocalTime.now() < LocalTime.of(23, 50)
    )

    private fun assumeClockAllowsAResetAheadToday() = assumeTrue(
        "skipped near midnight: a reset time a few hours ahead must still fall on today",
        LocalTime.now() > LocalTime.of(0, 5) && LocalTime.now() < LocalTime.of(20, 30)
    )

    /**
     * The next minute mark is then 20 to 45 seconds ahead. That leaves time to start before it,
     * and the first cleanup heartbeat, one minute after the start, comes well after it.
     */
    private fun awaitEarlyPartOfAMinute() {
        while (LocalTime.now().second !in 15..40) Thread.sleep(200L)
    }

    private fun awaitWallClock(atMs: Long) {
        while (System.currentTimeMillis() < atMs) Thread.sleep(100L)
    }

    /**
     * Waits for the reset time and for a tracker's first cleanup heartbeat. The heartbeat is a
     * main looper delay, so its wait is measured in uptime.
     */
    private fun awaitPast(resetMs: Long, trackerSetupUptime: Long) {
        awaitWallClock(resetMs + SHORT_AFTER_RESET_MS)
        while (SystemClock.uptimeMillis() - trackerSetupUptime <
            CLEANUP_HEARTBEAT_MS + HEARTBEAT_MARGIN_MS
        ) Thread.sleep(200L)
        onMain { } // the due heartbeat ran before this
        check(System.currentTimeMillis() > resetMs) { "the reset time has not passed" }
    }

    private fun awaitSettlementInto(useDayId: String) {
        val deadline = SystemClock.elapsedRealtime() + SETTLEMENT_WAIT_MS
        while (storedPool().second != useDayId) {
            check(SystemClock.elapsedRealtime() < deadline) { "no settlement: ${storedPool()}" }
            Thread.sleep(50L)
        }
    }

    private object NoScreenEffects : AppRuleEffects {
        override fun pressHome() = Unit
        override fun startActivity(intent: Intent) = Unit
        override fun setRulesOffNotice(shown: Boolean) = Unit
    }

    private companion object {
        const val GROUP = "usage-repro-group"
        const val RULE = "usage-repro-rule"
        const val PACKAGE = "neth.iecal.curbox.usagerepro.target"
        const val TWELVE_MINUTES_MS = 12 * 60_000L
        const val CLEANUP_HEARTBEAT_MS = 60_000L
        /** Well short of the heartbeat, which was posted just before its uptime was read. */
        const val BEFORE_HEARTBEAT_MS = 55_000L
        const val HEARTBEAT_MARGIN_MS = 5_000L
        const val SHORT_AFTER_RESET_MS = 1_000L
        const val SETTLEMENT_WAIT_MS = 15_000L
    }
}
