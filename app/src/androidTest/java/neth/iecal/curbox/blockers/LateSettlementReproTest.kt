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
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRuleGuardianOverrides
import neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

/**
 * The settlement of a use day must happen before the next reset even when its alarm is late or one
 * attempt fails (follow-up ticket 17).
 *
 * The clock is virtual: it starts at noon of day0, and moving it past midnight without draining
 * the fake scheduler is a late alarm. The reset time is midnight. Day0 has 10 saved minutes and
 * 30 extra minutes of which 12 are used, so a settlement stores 28. An [IllegalStateException]
 * means the setup did not hold, an [AssertionError] means the settlement was lost.
 *
 * Settings are saved first and put back afterwards. Curbox's accessibility service must be off.
 */
@RunWith(AndroidJUnit4::class)
class LateSettlementReproTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private lateinit var original: Settings
    private val cleanups = ArrayList<() -> Unit>()

    private val day0 = LocalDate.now()
    private val day1 = day0.plusDays(1)
    private val day2 = day0.plusDays(2)
    private val noon = millis(day0) + 12 * HOUR_MS
    private val scheduler = FakeWakeScheduler(noon, SystemClock.elapsedRealtime())
    private val service = RecordingService()
    private lateinit var blocker: AppRuleBlocker
    @Volatile private var rejectNextWrite = false
    /** Every settlement reads the settings once through this. */
    private val settlementRuns = AtomicInteger()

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
        if (::original.isInitialized) runBlocking { store.updateData { original } }
    }

    /** Control: the same fixture settles when the late alarm arrives before anything else. */
    @Test
    fun theLateAlarmAloneSettlesDay0() {
        startServiceAtNoonWithDay0Unsettled()
        passTheResetWithoutTheAlarm()

        scheduler.advanceWhenQuiescent(blocker, 0L)

        assertSettledBeforeTheNextReset()
    }

    /** The wake that setup books before the ready work must not settle a second time. */
    @Test
    fun oneConnectionSettlesOnceAndLaterWakeBookingsDoNotAddOne() {
        startServiceAtNoonWithDay0Unsettled()
        scheduler.advanceWhenQuiescent(blocker, 0L)
        check(settlementRuns.get() > 0) { "the connection did not settle" }

        turnScreenOff()
        changeSettingsAndAwaitApply {
            it.copy(isAppUsageTrackingEnabled = !it.isAppUsageTrackingEnabled)
        }
        scheduler.advanceWhenQuiescent(blocker, 2 * HOUR_MS)

        assertEquals("settlements before the reset", 1, settlementRuns.get())

        // It is now 14:00, so a 13:00 reset puts a boundary behind the noon settlement.
        changeSettingsAndAwaitApply { it.copy(useDayResetHour = 13) }
        scheduler.fireDueWakesWhenQuiescent(blocker)
        turnScreenOff()
        scheduler.fireDueWakesWhenQuiescent(blocker)

        assertEquals("one more settlement for the new boundary", 2, settlementRuns.get())
    }

    /** A */
    @Test
    fun screenOffBeforeTheLateAlarmStillSettlesDay0() {
        startServiceAtNoonWithDay0Unsettled()
        passTheResetWithoutTheAlarm()

        turnScreenOff()

        assertSettledBeforeTheNextReset()
    }

    /** B. The changed setting is no input of the settlement. */
    @Test
    fun settingsChangeBeforeTheLateAlarmStillSettlesDay0() {
        startServiceAtNoonWithDay0Unsettled()
        passTheResetWithoutTheAlarm()

        changeSettingsAndAwaitApply {
            it.copy(isAppUsageTrackingEnabled = !it.isAppUsageTrackingEnabled)
        }

        assertSettledBeforeTheNextReset()
    }

    /** C. The alarm is on time and the first save is refused. */
    @Test
    fun refusedSaveIsTriedAgainBeforeTheNextReset() {
        startServiceAtNoonWithDay0Unsettled()
        passTheResetWithoutTheAlarm()
        rejectNextWrite = true

        scheduler.advanceWhenQuiescent(blocker, 0L)
        check(!rejectNextWrite) { "the alarm made no save to refuse" }

        assertSettledBeforeTheNextReset()
    }

    /**
     * What A costs in the end: extra time given on day1 replaces the day0 grants, so a settlement
     * that waits for the next reset can no longer see what day0 left.
     */
    @Test
    fun extraTimeGivenOnDay1AfterAScreenOffKeepsWhatDay0Left() {
        startServiceAtNoonWithDay0Unsettled()
        passTheResetWithoutTheAlarm()
        turnScreenOff()
        drainUntilJustBeforeTheNextReset()

        changeSettingsAndAwaitApply {
            it.copy(
                appRuleOverrideState = AppRuleGuardianOverrides.grant(
                    it.appRuleOverrideState,
                    RULE,
                    day1.toString(),
                    30 * MINUTE_MS,
                    scheduler.currentWallClockMs
                )
            )
        }
        scheduler.advanceWhenQuiescent(blocker, millis(day2) + 1_000L - scheduler.currentWallClockMs)
        awaitPoolDay(day2)

        assertEquals("10 saved, 18 left of day0, 30 left of day1", 58L to day2.toString(), storedPool())
    }

    private fun startServiceAtNoonWithDay0Unsettled() {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        cleanups += { database.close() }
        val sessions = RoomCurrentUseDaySessionRepository(
            database.foregroundSessionDao(),
            database.foregroundLaunchDao(),
            database.appUsageDao(),
            database
        )
        runBlocking {
            store.updateData { day0Settings() }
            val id = sessions.startSessionAtGeneration(
                day0.toString(), PACKAGE, noon - 30 * MINUTE_MS, 0L, statisticsTracked = true
            )
            sessions.finishSession(id, noon - 18 * MINUTE_MS)
        }
        service.attach(context)
        blocker = AppRuleBlocker(
            depsFactory = { host, depsContext ->
                val manager = host.dataStoreManager
                DefaultAppRuleDepsFactory.create(host, depsContext).copy(
                    sessionRepository = sessions,
                    usageResetRepository = RoomUsageResetRepository(database),
                    rolloverCoordinator = AppRuleRolloverCoordinator(
                        dataStoreManager = manager,
                        sessionRepository = sessions,
                        wallClockMs = depsContext.rolloverWallClockMs,
                        onNonFatalError = depsContext.onNonFatalError,
                        readSettings = {
                            settlementRuns.incrementAndGet()
                            manager.settings.first()
                        },
                        writeRolloverState = { state, basedOn ->
                            if (rejectNextWrite) {
                                rejectNextWrite = false
                                false
                            } else {
                                manager.writeAppRuleRolloverState(state, basedOn)
                            }
                        }
                    ),
                    foregroundObservationSource = emptyScreen(),
                    newBlockOverlayWindows = { _, _, _ -> RecordingBlockOverlayWindows() },
                    effects = NoScreenEffects,
                    newWakeScheduler = { scheduler }
                )
            }
        ).apply {
            wallClockMsProvider = { scheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { scheduler.currentElapsedRealtimeMs }
        }
        var readyFailure: Throwable? = null
        onMain {
            blocker.setup(service, onReady = {
                readyFailure = runCatching {
                    blocker.setupReceivers()
                    blocker.triggerSettlementCatchup()
                }.exceptionOrNull()
            })
        }
        cleanups += { onMain { blocker.onDestroy() } }
        awaitReady(blocker)
        check(readyFailure == null) { "the ready work failed: $readyFailure" }
        scheduler.deliverWakesOnMain(blocker)
        check(settlementWake()?.dueAtWallClockMs == millis(day1)) {
            "no settlement alarm was set for the reset: ${settlementWake()}"
        }
    }

    /** Both clocks move and nothing is drained, so the alarm is due and has not arrived. */
    private fun passTheResetWithoutTheAlarm() {
        awaitQuiescent(blocker)
        val delta = millis(day1) + MINUTE_MS - scheduler.currentWallClockMs
        scheduler.currentWallClockMs += delta
        scheduler.currentElapsedRealtimeMs += delta
        check(storedPool() == 10L to day0.toString()) { "settled too early: ${storedPool()}" }
    }

    private fun turnScreenOff() {
        val receiver = service.registeredReceivers
            .first { (_, filter) -> filter.hasAction(Intent.ACTION_SCREEN_OFF) }
            .first
        val before = settlementWake()?.token
        onMain { receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF)) }
        check(settlementWake()?.token != before || storedPool().second == day1.toString()) {
            "the screen off did not reach the blocker"
        }
    }

    /** The settings collector is not tracked by [awaitQuiescent], so wait for what it causes. */
    private fun changeSettingsAndAwaitApply(change: (Settings) -> Settings) {
        val before = settlementWake()?.token
        runBlocking { store.updateData(change) }
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        while (settlementWake()?.token == before) {
            check(SystemClock.elapsedRealtime() < deadline) { "the change was not applied" }
            Thread.sleep(20L)
        }
        awaitQuiescent(blocker)
    }

    /** Fires every wake the blocker asks for before the next reset, so any retry time counts. */
    private fun drainUntilJustBeforeTheNextReset() {
        scheduler.advanceWhenQuiescent(blocker, millis(day2) - 1L - scheduler.currentWallClockMs)
        awaitPoolDay(day1)
    }

    /** Returns at the deadline too, so that the caller's assertion reports the stored value. */
    private fun awaitPoolDay(day: LocalDate) {
        val deadline = SystemClock.elapsedRealtime() + WAIT_MS
        while (storedPool().second != day.toString() && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50L)
        }
        awaitQuiescent(blocker)
    }

    private fun assertSettledBeforeTheNextReset() {
        drainUntilJustBeforeTheNextReset()
        val next = settlementWake()?.let { Instant.ofEpochMilli(it.dueAtWallClockMs) }
        assertEquals(
            "pool and settled day before the reset of $day2, next settlement wake $next",
            28L to day1.toString(),
            storedPool()
        )
    }

    private fun settlementWake() = scheduler.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)

    private fun day0Settings() = Settings(
        useDayResetHour = 0,
        useDayResetMinute = 0,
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
                    // Three days ahead, so day0 to day2 all save unused time.
                    unlockDays = setOf(day0.plusDays(3).dayOfWeek.value % 7)
                )
            )
        ),
        appRuleOverrideState = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(),
            RULE,
            day0.toString(),
            30 * MINUTE_MS,
            noon - HOUR_MS
        ),
        appRuleRolloverState = AppRuleRolloverState(
            pools = mapOf(RULE to RuleRolloverPool(RULE, 10L, day0.toString()))
        )
    )

    private fun storedPool(): Pair<Long, String> {
        val pool = runBlocking { store.data.first() }.appRuleRolloverState.pools[RULE]
        return (pool?.accumulatedMinutes ?: -1L) to pool?.lastSettledUseDayId.orEmpty()
    }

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

    private fun millis(day: LocalDate) =
        day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private object NoScreenEffects : AppRuleEffects {
        override fun pressHome() = Unit
        override fun startActivity(intent: Intent) = Unit
        override fun setRulesOffNotice(shown: Boolean) = Unit
    }

    private companion object {
        const val GROUP = "late-settlement-group"
        const val RULE = "late-settlement-rule"
        const val PACKAGE = "neth.iecal.curbox.latesettlement.target"
        const val MINUTE_MS = 60_000L
        const val HOUR_MS = 3_600_000L
        const val WAIT_MS = 5_000L
    }
}
