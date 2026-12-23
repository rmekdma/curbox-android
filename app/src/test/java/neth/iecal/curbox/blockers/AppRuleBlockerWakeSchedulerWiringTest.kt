package neth.iecal.curbox.blockers

import neth.iecal.curbox.domain.apprules.sinceGeneration
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.settlementWakeAtMs
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.UseDayResetTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AppRuleBlockerWakeSchedulerWiringTest {

    private companion object {
        const val TEST_PACKAGE = "com.example.target"
    }

    private fun getField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun invokePrivate(target: Any, name: String, vararg args: Any?) {
        val method = target.javaClass.declaredMethods.first {
            (it.name == name || it.name.startsWith("$name-")) && it.parameterTypes.size == args.size
        }
        method.isAccessible = true
        method.invoke(target, *args)
    }

    private fun sampleSnapshot(): AppRuleSnapshot {
        val group = AppRuleAppGroup(id = "grp1", name = "Group 1", selectedPackages = listOf(TEST_PACKAGE))
        val rule = AppRule(
            id = "rule1",
            name = "Rule 1",
            appGroupId = "grp1",
            allowedMinutes = 60
        )
        return AppRuleSnapshot(appGroups = listOf(group), appRules = listOf(rule))
    }

    @Test
    fun scheduleRecheckDelegatesToWakeSchedulerAndCancelsCleanly() {
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = 1_000_000_000L,
            initialElapsedRealtimeMs = 10_000L
        )

        var wallClock = 1_000_000_000L
        var elapsed = 10_000L
        val blocker = AppRuleBlocker().apply {
            wallClockMsProvider = { wallClock }
            elapsedRealtimeMsProvider = { elapsed }
            wakeScheduler = fakeScheduler
        }

        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(TEST_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(sampleSnapshot())

        // Schedule a recheck for 5000ms in the future
        invokePrivate(blocker, "scheduleRecheck", TEST_PACKAGE, 5_000L, 20_000L, 0L)

        // 1. Verify FakeWakeScheduler received the schedule call
        assertTrue(fakeScheduler.hasScheduled(TEST_PACKAGE))
        val scheduledWake = fakeScheduler.getScheduled(TEST_PACKAGE)
        assertNotNull(scheduledWake)
        val expectedDueWallClockMs = 1_000_005_000L
        assertEquals(expectedDueWallClockMs, scheduledWake?.dueAtWallClockMs)

        // 2. Cancel recheck and verify scheduler is updated
        invokePrivate(blocker, "cancelScheduledRecheck", TEST_PACKAGE, null)
        assertFalse(fakeScheduler.hasScheduled(TEST_PACKAGE))

        blocker.onDestroy()
    }

    @Test
    fun triggerWakeFromSchedulerReconcilesAndTriggersObservationCheck() {
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = 1_000_000_000L,
            initialElapsedRealtimeMs = 10_000L
        )

        var wallClock = 1_000_000_000L
        var elapsed = 10_000L
        val observationChecks = AtomicInteger(0)
        val blocker = AppRuleBlocker().apply {
            wallClockMsProvider = { wallClock }
            elapsedRealtimeMsProvider = { elapsed }
            visibleApplicationCheckPostDelayed = { _, _ ->
                observationChecks.incrementAndGet()
                true
            }
            wakeScheduler = fakeScheduler
        }

        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(TEST_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(sampleSnapshot())

        invokePrivate(blocker, "scheduleRecheck", TEST_PACKAGE, 5_000L, 20_000L, 0L)
        assertTrue(fakeScheduler.hasScheduled(TEST_PACKAGE))

        // Trigger wake through fakeScheduler
        val triggered = fakeScheduler.triggerWake(TEST_PACKAGE)
        assertTrue(triggered)

        // Verify that scheduler no longer has the package scheduled
        assertFalse(fakeScheduler.hasScheduled(TEST_PACKAGE))

        // Verify that a visible application check was posted (observation wake)
        assertTrue(observationChecks.get() > 0)

        blocker.onDestroy()
    }

    @Test
    fun cancelAllDelegatesToWakeScheduler() {
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = 1_000_000_000L,
            initialElapsedRealtimeMs = 10_000L
        )

        val blocker = AppRuleBlocker().apply {
            wallClockMsProvider = { 1_000_000_000L }
            elapsedRealtimeMsProvider = { 10_000L }
            wakeScheduler = fakeScheduler
        }

        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(TEST_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(sampleSnapshot())

        invokePrivate(blocker, "scheduleRecheck", TEST_PACKAGE, 5_000L, 20_000L, 0L)
        assertTrue(fakeScheduler.hasScheduled(TEST_PACKAGE))

        // Cancel all
        invokePrivate(blocker, "cancelScheduledRechecks")

        assertFalse(fakeScheduler.hasScheduled(TEST_PACKAGE))
        assertEquals(0, fakeScheduler.scheduledCount())

        blocker.onDestroy()
    }

    @Test
    fun scheduleNextSettlementAlarmSchedulesAlarmForSettlementKey() {
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = 1_000_000_000L,
            initialElapsedRealtimeMs = 10_000L
        )

        val blocker = AppRuleBlocker().apply {
            wallClockMsProvider = { 1_000_000_000L }
            elapsedRealtimeMsProvider = { 10_000L }
            wakeScheduler = fakeScheduler
        }

        setField(blocker, "setupReady", true)

        blocker.scheduleNextSettlementAlarm()

        assertTrue(fakeScheduler.hasScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY))
        val scheduled = fakeScheduler.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)
        assertNotNull(scheduled)
        assertEquals("nothing has been settled yet", 1_000_000_000L, scheduled!!.dueAtWallClockMs)

        blocker.onDestroy()
    }

    @Test
    fun settlementWakeTriggerExecutesReconciliationAndReschedulesAlarm() {
        val nowMs = java.time.Instant.parse("2026-08-18T05:00:00Z").toEpochMilli()
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = nowMs,
            initialElapsedRealtimeMs = 10_000L
        )

        val reconciled = java.util.concurrent.atomic.AtomicBoolean(false)
        val latch = java.util.concurrent.CountDownLatch(1)

        val rule = AppRule(
            id = "rule1",
            name = "Rule 1",
            appGroupId = "grp1",
            rolloverEnabled = true,
            allowedMinutes = 60
        )
        val initialPool = RuleRolloverPool(ruleId = "rule1", accumulatedMinutes = 10L, lastSettledUseDayId = "2026-08-17")
        val coordinator = neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator(
            sessionRepository = object : neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository {
                override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long = 1L
                override suspend fun finishSession(id: Long, endedAtMs: Long) {}
                override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) {}
                override suspend fun sessionsForUseDay(useDayId: String): List<neth.iecal.curbox.data.models.ForegroundSession> = emptyList()

                override suspend fun sessionsForUseDay(
                    useDayId: String,
                    generationStartedAtMs: Long
                ): List<neth.iecal.curbox.data.models.ForegroundSession> = emptyList()
                override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) {}
            },
            zone = { java.time.ZoneId.of("UTC") },
            readSettings = {
                Settings(
                    appRuleSnapshot = AppRuleSnapshot(
                        appRules = listOf(rule),
                        appGroups = listOf(AppRuleAppGroup(id = "grp1", name = "Group 1", selectedPackages = listOf(TEST_PACKAGE)))
                    ),
                    appRuleRolloverState = AppRuleRolloverState(pools = mapOf(rule.id to initialPool)),
                    useDayResetHour = 4,
                    useDayResetMinute = 0
                )
            },
            writeRolloverState = { _, _ ->
                reconciled.set(true)
                latch.countDown()
                true
            }
        )

        val ownerQueue = QueueOwnerPost()
        val blocker = AppRuleBlocker(ownerPost = ownerQueue).apply {
            wallClockMsProvider = { nowMs }
            elapsedRealtimeMsProvider = { 10_000L }
            wakeScheduler = fakeScheduler
            rolloverCoordinator = coordinator
            visibleApplicationCheckPostDelayed = { _, _ -> true }
        }

        setField(blocker, "setupReady", true)
        blocker.scheduleNextSettlementAlarm()
        assertTrue(fakeScheduler.hasScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY))

        // Trigger wake from scheduler
        val triggered = fakeScheduler.triggerWake(AppRuleBlocker.SETTLEMENT_WAKE_KEY)
        assertTrue(triggered)

        assertTrue(latch.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(reconciled.get())

        // A retry is booked before the reconcile. Only the catchup's owner task, which knows that
        // the save worked, moves the wake to the next reset.
        val catchup = ownerQueue.awaitNext()
        assertEquals(nowMs + 60_000L, settlementDueAt(fakeScheduler))
        catchup.run()
        ownerQueue.runAll()
        assertEquals(
            ConfigurableUseDayCalculator().nextResetBoundaryAfter(nowMs),
            settlementDueAt(fakeScheduler)
        )

        blocker.onDestroy()
    }

    /** Follow-up ticket 17, case C on the path without a decision worker. */
    @Test
    fun refusedSettlementSaveIsTriedAgainBeforeTheNextReset() {
        val nowMs = java.time.Instant.parse("2026-08-18T05:00:00Z").toEpochMilli()
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = nowMs,
            initialElapsedRealtimeMs = 10_000L
        )
        val refused = AtomicInteger(0)
        val coordinator = neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator(
            sessionRepository = object : neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository {
                override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long = 1L
                override suspend fun finishSession(id: Long, endedAtMs: Long) {}
                override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) {}
                override suspend fun sessionsForUseDay(useDayId: String): List<neth.iecal.curbox.data.models.ForegroundSession> = emptyList()
                override suspend fun sessionsForUseDay(
                    useDayId: String,
                    generationStartedAtMs: Long
                ): List<neth.iecal.curbox.data.models.ForegroundSession> = emptyList()
                override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) {}
            },
            readSettings = {
                Settings(
                    appRuleSnapshot = sampleSnapshot(),
                    appRuleRolloverState = AppRuleRolloverState(
                        pools = mapOf("rule1" to RuleRolloverPool("rule1", 10L, "2026-08-17"))
                    )
                )
            },
            writeRolloverState = { _, _ ->
                refused.incrementAndGet()
                false
            }
        )
        val ownerQueue = QueueOwnerPost()
        val blocker = AppRuleBlocker(ownerPost = ownerQueue).apply {
            wallClockMsProvider = { nowMs }
            elapsedRealtimeMsProvider = { 10_000L }
            wakeScheduler = fakeScheduler
            rolloverCoordinator = coordinator
            visibleApplicationCheckPostDelayed = { _, _ -> true }
        }
        setField(blocker, "setupReady", true)
        blocker.scheduleNextSettlementAlarm()
        val nextResetMs = ConfigurableUseDayCalculator().nextResetBoundaryAfter(nowMs)

        check(fakeScheduler.triggerWake(AppRuleBlocker.SETTLEMENT_WAKE_KEY)) { "no alarm to deliver" }
        ownerQueue.awaitNext().run()
        ownerQueue.runAll()
        check(refused.get() == 1) { "the save was not refused once: ${refused.get()}" }

        val retry = fakeScheduler.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)
        assertTrue(
            "a refused settlement must be tried again before the next reset, " +
                "next wake ${retry?.let { java.time.Instant.ofEpochMilli(it.dueAtWallClockMs) }}, " +
                "next reset ${java.time.Instant.ofEpochMilli(nextResetMs)}",
            retry != null && retry.dueAtWallClockMs < nextResetMs
        )

        blocker.onDestroy()
    }

    @Test
    fun failingSettlementIsTriedAtWideningIntervalsUpToAnHour() {
        val harness = SettlementHarness(accept = { false })

        val minutesToNextTry = List(8) {
            harness.wakeAndFinish()
            (harness.dueAt() - harness.nowMs) / 60_000L
        }

        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L), minutesToNextTry)
        harness.blocker.onDestroy()
    }

    @Test
    fun settledDayIsNotSettledAgainUntilTheNextResetAndTheIntervalStartsOver() {
        var accepted = false
        val harness = SettlementHarness(accept = { accepted })
        // The blocker starts with the default reset time of 04:00.
        val nextResetMs = localMillis(2026, 8, 19, 4)

        harness.wakeAndFinish()
        harness.wakeAndFinish()
        accepted = true
        harness.wakeAndFinish()
        // A screen off and a settings publication only book the wake again.
        repeat(3) { harness.blocker.scheduleNextSettlementAlarm() }
        assertEquals(nextResetMs, harness.dueAt())

        accepted = false
        harness.wakeAndFinish()
        assertEquals(harness.nowMs + 60_000L, harness.dueAt())
        harness.blocker.onDestroy()
    }

    @Test
    fun settlementWhoseResultNeverArrivesIsStillTriedAgain() {
        val harness = SettlementHarness(accept = { true })

        harness.wake()
        // The result is never run, as when its worker was replaced.
        harness.ownerQueue.awaitNext()

        assertEquals(harness.nowMs + 60_000L, harness.dueAt())
        harness.blocker.onDestroy()
    }

    @Test
    fun resetTimeChangeThatPutsABoundaryBehindTheLastSettlementMakesItDue() {
        val zone = java.time.ZoneId.of("UTC")
        fun at(text: String) = java.time.Instant.parse(text).toEpochMilli()
        fun wake(resetHour: Int) = settlementWakeAtMs(
            settledAtMs = at("2026-08-18T05:00:00Z"),
            retryAtMs = 0L,
            nowMs = at("2026-08-18T15:00:00Z"),
            calculator = ConfigurableUseDayCalculator(zone, UseDayResetTime(resetHour, 0))
        )

        assertEquals(at("2026-08-19T04:00:00Z"), wake(resetHour = 4))
        assertEquals(at("2026-08-18T14:00:00Z"), wake(resetHour = 14))
    }

    @Test
    fun clockSetBackDoesNotHoldTheSettlementWakeInTheOldFuture() {
        val calculator = ConfigurableUseDayCalculator(java.time.ZoneId.of("UTC"), UseDayResetTime(0, 0))
        fun at(text: String) = java.time.Instant.parse(text).toEpochMilli()
        val now = at("2026-08-10T12:00:00Z")

        assertEquals(
            at("2026-08-11T00:00:00Z"),
            settlementWakeAtMs(at("2026-08-18T05:00:00Z"), 0L, now, calculator)
        )
        assertEquals(
            at("2026-08-10T13:00:00Z"),
            settlementWakeAtMs(null, at("2026-08-18T05:00:00Z"), now, calculator)
        )
    }

    /** A blocker without a decision worker whose clock moves to each settlement wake. */
    private inner class SettlementHarness(accept: () -> Boolean) {
        var nowMs = localMillis(2026, 8, 18, 12)
        val scheduler = FakeWakeScheduler(
            initialWallClockMs = nowMs,
            initialElapsedRealtimeMs = 10_000L
        )
        val ownerQueue = QueueOwnerPost()
        val blocker = AppRuleBlocker(ownerPost = ownerQueue).apply {
            wallClockMsProvider = { nowMs }
            elapsedRealtimeMsProvider = { 10_000L }
            wakeScheduler = scheduler
            visibleApplicationCheckPostDelayed = { _, _ -> true }
            rolloverCoordinator = neth.iecal.curbox.domain.apprules.AppRuleRolloverCoordinator(
                sessionRepository = NoSessions,
                readSettings = {
                    Settings(
                        appRuleSnapshot = sampleSnapshot(),
                        appRuleRolloverState = AppRuleRolloverState(
                            pools = mapOf("rule1" to RuleRolloverPool("rule1", 10L, "2026-08-17"))
                        )
                    )
                },
                writeRolloverState = { _, _ -> accept() }
            )
        }

        init {
            setField(blocker, "setupReady", true)
            blocker.scheduleNextSettlementAlarm()
        }

        fun dueAt() = settlementDueAt(scheduler)

        fun wake() {
            nowMs = maxOf(nowMs, dueAt())
            check(scheduler.triggerWake(AppRuleBlocker.SETTLEMENT_WAKE_KEY)) { "no alarm to deliver" }
        }

        fun wakeAndFinish() {
            wake()
            ownerQueue.awaitNext().run()
            ownerQueue.runAll()
        }
    }

    private object NoSessions : neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long = 1L
        override suspend fun finishSession(id: Long, endedAtMs: Long) {}
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) {}
        override suspend fun sessionsForUseDay(useDayId: String): List<neth.iecal.curbox.data.models.ForegroundSession> = emptyList()
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<neth.iecal.curbox.data.models.ForegroundSession> = emptyList()
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) {}
    }

    private fun localMillis(year: Int, month: Int, day: Int, hour: Int): Long =
        java.time.LocalDateTime.of(year, month, day, hour, 0)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun settlementDueAt(scheduler: FakeWakeScheduler): Long =
        checkNotNull(scheduler.getScheduled(AppRuleBlocker.SETTLEMENT_WAKE_KEY)) {
            "no settlement wake"
        }.dueAtWallClockMs

    @Test
    fun destroyDropsOwnerTasksThatHaveNotRunYet() {
        val ownerQueue = QueueOwnerPost()
        val blocker = AppRuleBlocker(ownerPost = ownerQueue).apply {
            elapsedRealtimeMsProvider = { 10_000L }
        }
        val ran = AtomicInteger(0)
        blocker.postToOwner("before destroy") { ran.incrementAndGet() }

        blocker.onDestroy()
        ownerQueue.runAll()

        assertEquals(0, ran.get())
    }

    /** Holds owner tasks until the test runs them, in post order, on the test thread. */
    private class QueueOwnerPost : OwnerPost {
        private val tasks = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        // Delayed tasks wait here and never run: these tests do not advance time.
        private val delayed = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

        fun awaitNext(): Runnable =
            checkNotNull(tasks.poll(2, java.util.concurrent.TimeUnit.SECONDS)) { "no owner task was posted" }

        fun runAll() {
            while (true) (tasks.poll() ?: return).run()
        }

        override fun post(task: Runnable) {
            tasks.add(task)
        }

        override fun postDelayed(task: Runnable, delayMs: Long): Boolean = delayed.add(task)

        override fun remove(task: Runnable) {
            tasks.remove(task)
            delayed.remove(task)
        }

        override fun isOwnerThread(): Boolean = true

        override fun removeAll() {
            tasks.clear()
            delayed.clear()
        }
    }
}
