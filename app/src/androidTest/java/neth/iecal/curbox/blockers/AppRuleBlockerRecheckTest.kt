package neth.iecal.curbox.blockers

import neth.iecal.curbox.domain.apprules.sinceGeneration
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.AppRuleTimeRange
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt
import neth.iecal.curbox.data.models.GuardianApprovalGrantOrigin
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRuleEnforcement
import neth.iecal.curbox.domain.apprules.AppRuleGuardianOverrides
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleRecheckPlan
import neth.iecal.curbox.domain.apprules.AppRuleSnapshotCoordinator
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.GuardianApprovalCoordinator
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.LifecycleGeneration
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.RecheckPlanUpdate
import neth.iecal.curbox.domain.apprules.SerializedDecisionWorker
import neth.iecal.curbox.domain.apprules.RuntimeRevision
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.domain.apprules.SourceOrderIdentity
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.RoomUsageResetRepository
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** Regression coverage for foreground app-rule checks and their recheck boundaries. */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerRecheckTest {
    @Test
    fun anOpenGuardianDismissesOnlyAfterTheLastScheduledDenialExpires() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val start = ZonedDateTime.now().withHour(12).withMinute(0).withSecond(30).withNano(0)
        val startMs = start.toInstant().toEpochMilli()
        val scheduler = FakeWakeScheduler(initialWallClockMs = startMs)
        val blocker = AppRuleBlocker(wakeScheduler = scheduler).apply {
            wallClockMsProvider = { scheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { scheduler.currentElapsedRealtimeMs }
        }
        scheduler.deliverWakesOnMain(blocker)
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val snapshots = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        val global = snapshotWithGlobalDeny().appRules.single()
        val applied = AppRuleSnapshot(
            appRules = listOf(
                global.copy(timeRanges = listOf(AppRuleTimeRange(720, 721))),
                global.copy(id = "later", timeRanges = listOf(AppRuleTimeRange(720, 722)))
            )
        )
        snapshots.accept(applied)
        installStoredSettingsInput(blocker, StoredSettingsInput(Settings(appRuleSnapshot = applied)))
        val requestId = "scheduled-guardian"
        openGuardianOwnerForTest(blocker, PACKAGE, requestId, TEST_GUARDIAN_CONNECTION_ID)
        val receiver = getField(blocker, "guardianReceiver") as android.content.BroadcastReceiver
        val dismissals = {
            service.sentBroadcasts.filter {
                it.action == GuardianApprovalActivity.INTENT_ACTION_AUTO_DISMISS
            }
        }
        try {
            onMain {
                receiver.onReceive(
                    service,
                    guardianLifecycleIntent(
                        GuardianApprovalActivity.INTENT_ACTION_OPENED,
                        PACKAGE,
                        requestId,
                        TEST_GUARDIAN_CONNECTION_ID
                    )
                )
            }
            fun hasWakeAt(atMs: Long) = scheduler.scheduledKeys().any {
                scheduler.getScheduled(it)?.dueAtWallClockMs == atMs
            }
            assertTrue(awaitCondition { hasWakeAt(startMs + 30_000L) })
            scheduler.advanceWhenQuiescent(blocker, 30_000L)
            assertTrue(awaitCondition { hasWakeAt(startMs + 90_000L) })
            assertTrue(dismissals().isEmpty())

            scheduler.advanceWhenQuiescent(blocker, 60_000L)
            assertTrue(awaitCondition { dismissals().isNotEmpty() })
            assertEquals(
                requestId,
                dismissals().single().getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
            )
            assertTrue(noGuardianLaunch(service))
        } finally {
            destroyOnMain(blocker)
        }
    }

    @Test
    fun deniedAppIsCoveredAndTheServiceNeverLaunchesTheGuardianScreen() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        // The device screen state must not decide the outcome: a sleeping device defers every check.
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker, PACKAGE)

        assertTrue(
            "active zero allowance rule must cover the app",
            awaitCondition { overlay.isCovered(PACKAGE) }
        )
        // A launch, if the service still did one, is posted right after the cover.
        awaitQuiescent(blocker)
        assertTrue(
            "the service must not launch the guardian screen; started=${service.startedActivities}",
            noGuardianLaunch(service)
        )
        destroyOnMain(blocker)
    }

    @Test
    fun closeGuardianForInstrumentationClosesTheActivePackageOnlyWhenPackageMatches() {
        val blocker = AppRuleBlocker()
        installObservation(
            blocker,
            emptyWindowObservation(::deviceInteractive, ::deviceKeyguardLocked)
        )
        setField(blocker, "setupReady", true)
        openGuardianOwnerForTest(blocker, PACKAGE, "screen-$PACKAGE", TEST_GUARDIAN_CONNECTION_ID)

        assertFalse(onMain { blocker.closeGuardianForInstrumentation(OTHER_PACKAGE) })
        assertTrue(onMain { blocker.closeGuardianForInstrumentation(PACKAGE) })
        destroyOnMain(blocker)
    }

    @Test
    fun screenOffImmediatelyEndsForegroundEvidenceAndInvalidatesPendingRecheck() {
        assertFalse(
            "a recheck queued before screen off must not cover the app",
            coversAfterQueuedRecheck(screenOffFirst = true)
        )
        assertTrue(
            "the same recheck covers the app while the screen stays on",
            coversAfterQueuedRecheck(screenOffFirst = false)
        )
    }

    /**
     * Queues the recheck of a due boundary for a denied app in front, optionally turns the screen
     * off before it runs, and reports whether the app was ever covered. The display reads stay
     * unlocked, so only the screen off broadcast can stop the queued recheck.
     */
    private fun coversAfterQueuedRecheck(screenOffFirst: Boolean): Boolean {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val queued = ArrayDeque<Runnable>()
        val fakeScheduler = FakeWakeScheduler()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                queued.addLast(runnable)
                true
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        setField(blocker, "currentForegroundPackage", PACKAGE)
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        assertTrue("the boundary must be registered before the screen turns off", fakeScheduler.hasScheduled(PACKAGE))
        assertTrue("the due wake must enqueue guarded visibility work", onMain { fakeScheduler.triggerWake(PACKAGE) })
        if (screenOffFirst) {
            val screenReceiver = getField(blocker, "screenReceiver") as android.content.BroadcastReceiver
            onMain { screenReceiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF)) }
        }
        val queuedCheck = queued.removeFirst()
        onMain { queuedCheck.run() }
        awaitQuiescent(blocker)
        if (screenOffFirst) {
            assertTrue(
                "screen-off must cancel package boundaries while retaining settlement reconciliation",
                PACKAGE !in scheduledKeys(blocker) &&
                    AppRuleBlocker.SETTLEMENT_WAKE_KEY in scheduledKeys(blocker)
            )
        }
        val covered = overlay.shown.isNotEmpty()
        destroyOnMain(blocker)
        return covered
    }

    @Test
    fun screenOffClosesLastClassifiedTargetAfterEssentialEvent() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        var activePackage = PACKAGE
        val repository = SessionRecordingRepository()
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = activePackage) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(activePackage),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(
            blocker,
            "usageResetRepository",
            RoomUsageResetRepository(AppDatabase.getInstance(service))
        )
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithTargetAllowance())

        sendWindowEventOnMain(blocker, PACKAGE)
        assertTrue("target session must start", awaitCondition { repository.startedPackages.contains(PACKAGE) })

        activePackage = service.packageName
        sendWindowEventOnMain(blocker, service.packageName)
        val screenReceiver = getField(blocker, "screenReceiver") as android.content.BroadcastReceiver
        onMain { screenReceiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF)) }

        assertTrue(
            "SCREEN_OFF must close the last classified target after an essential event",
            awaitCondition { repository.finishedPackages.contains(PACKAGE) }
        )
        assertTrue(service.packageName !in repository.startedPackages)
        destroyOnMain(blocker)
    }

    @Test
    fun staleEvaluationCannotRegisterBoundaryAfterScreenOffInvalidation() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        var screenInteractive = true
        val fakeScheduler = FakeWakeScheduler()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { screenInteractive }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                },
                interactive = { screenInteractive }
            )
        )
        val repository = EmptySessionRepository()
        val invalidated = AtomicBoolean(false)
        val callbackFinished = AtomicBoolean(false)
        blocker.evaluationResultObserver = {
            if (invalidated.compareAndSet(false, true)) {
                screenInteractive = false
                try {
                    invokePrivate(blocker, "handleScreenOff")
                } finally {
                    callbackFinished.set(true)
                }
            }
        }
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(
            blocker,
            "usageResetRepository",
            RoomUsageResetRepository(AppDatabase.getInstance(service))
        )
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val now = System.currentTimeMillis()
        val useDayId = ConfigurableUseDayCalculator().idAt(now)
        setField(
            blocker,
            "overrideState",
            AppRuleGuardianOverrides.grant(
                AppRuleOverrideState(useDayId),
                "target",
                useDayId,
                grantedMillis = 3_000L,
                grantedAtMs = now
            )
        )
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithTargetAllowance())

        sendWindowEventOnMain(blocker)

        assertTrue(
            "the evaluation must reach the invalidation seam",
            awaitCondition { invalidated.get() }
        )
        assertTrue(
            "the stale worker callback must complete before checking the scheduler",
            awaitCondition { callbackFinished.get() }
        )
        awaitQuiescent(blocker)
        // The settlement wake is registered on every screen off, so only the target key counts.
        assertFalse(
            "screen-off invalidation must discard an in-flight boundary plan; scheduled=" +
                fakeScheduler.scheduledKeys(),
            fakeScheduler.hasScheduled(PACKAGE)
        )
        destroyOnMain(blocker)
    }

    @Test
    fun displayReadFailureDefersWithoutEvaluatingOrTreatingTheScreenAsUnlocked() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { error("display interactivity read failed") }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                },
                interactive = { error("display interactivity read failed") }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker)
        awaitQuiescent(blocker)

        assertTrue(overlay.shown.isEmpty())
        assertTrue(noGuardianLaunch(service))
        destroyOnMain(blocker)
    }

    @Test
    fun positiveGuardianRemainderSchedulesARecheckWithoutAnotherWindowEvent() {
        assertGuardianRemainderRechecksTheApp(
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
    }

    /**
     * No active root and an empty, unknown window list: what this test saw before the observation
     * adapter existed. Recent real event evidence alone must carry the wake to a cover.
     */
    @Test
    fun positiveGuardianRemainderRechecksTheAppWhenTheWindowListIsEmptyAndUnknown() {
        assertGuardianRemainderRechecksTheApp(emptyWindowObservation({ true }, { false }))
    }

    private fun assertGuardianRemainderRechecksTheApp(observation: SnapshotForegroundObservation) {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val now = System.currentTimeMillis()
        val grantedMillis = 3_000L
        val scheduler = FakeWakeScheduler(
            initialWallClockMs = now,
            initialElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        val blocker = AppRuleBlocker(wakeScheduler = scheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            wallClockMsProvider = { scheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { scheduler.currentElapsedRealtimeMs }
        }
        scheduler.deliverWakesOnMain(blocker)
        installObservation(blocker, observation)
        val useDayId = ConfigurableUseDayCalculator().idAt(now)
        // The app stays in front from `now` until the virtual clock's current time, so the
        // guardian time is spent as the clock moves.
        val repository = ForegroundSinceRepository(
            useDayId = useDayId,
            packageName = PACKAGE,
            startedAtMs = now,
            nowMs = { scheduler.currentWallClockMs }
        )
        val overrideState = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(useDayId),
            "target",
            useDayId,
            grantedMillis = grantedMillis,
            grantedAtMs = now
        )
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        setField(blocker, "overrideState", overrideState)
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        // The target rule allows nothing by itself, so only the guardian remainder keeps it open.
        coordinator.accept(snapshotWithTargetAllowance())

        sendWindowEventOnMain(blocker)
        assertTrue(
            "the guardian remainder must schedule a recheck (scheduled=${scheduler.scheduledKeys()})",
            awaitCondition { scheduler.hasScheduled(PACKAGE) }
        )
        assertEquals(
            "the recheck must land where the guardian time ends",
            now + grantedMillis,
            scheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        )
        // No event arrives from here on. Only the scheduled recheck can show the cover.
        awaitQuiescent(blocker)
        assertTrue(
            "the app must stay open while guardian time remains (covers=${overlay.shown.size})",
            overlay.shown.isEmpty()
        )

        scheduler.advanceWhenQuiescent(blocker, grantedMillis)

        assertTrue(
            "the recheck at the end of the guardian time must cover the app " +
                "(covers=${overlay.shown.size}, scheduled=${scheduler.scheduledKeys()})",
            awaitCondition { overlay.isCovered(PACKAGE) }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun allAppsRuleEvaluatesCurrentPackageWhenLauncherListingOmitsIt() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(blocker, emptyWindowObservation({ true }, { false }))
        val repository = EmptySessionRepository()
        val launchablePackages = setOf("com.example.other")
        val packageReader = AppRulePackageScopeReader(
            launchableReader = { launchablePackages },
            essentialReader = { emptySet() }
        )
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "packageScopeReader", packageReader)
        onMain { invokePrivate(blocker, "refreshPackageScope") }
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker)
        assertTrue(
            "an all-apps rule must include the current package even when the launcher listing omits it",
            awaitCondition { overlay.shown.isNotEmpty() }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun scheduledRecheckReevaluatesGlobalDenialAfterTargetUsageAndGuardianExtra() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val zone = ZoneId.systemDefault()
        val activeBoundary = ZonedDateTime.now(zone)
            .plusDays(1)
            .withHour(11)
            .withMinute(0)
            .withSecond(0)
            .withNano(0)
        val now = activeBoundary.minusMinutes(1).toInstant().toEpochMilli()
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = now,
            initialElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler)
        blocker.wallClockMsProvider = { fakeScheduler.currentWallClockMs }
        blocker.elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
        blocker.screenInteractiveProvider = { true }
        blocker.keyguardLockedProvider = { false }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(OTHER_PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val useDayId = ConfigurableUseDayCalculator(zone = zone).idAt(now)
        val repository = EmptySessionRepository(
            sessions = listOf(
                ForegroundSession(
                    useDayId = useDayId,
                    packageName = PACKAGE,
                    // Consume the full direct allowance so the guardian remainder is what keeps
                    // this package open during the first check.
                    startedAtMs = now - 60_000L,
                    endedAtMs = now
                )
            )
        )
        val overrideState = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(useDayId),
            "target",
            useDayId,
            // Keep a guardian remainder that expires at the test boundary. The fake clock makes
            // this full minute deterministic without waiting in real time.
            grantedMillis = 60_000L,
            grantedAtMs = now
        )
        val packageReader = AppRulePackageScopeReader(
            launchableReader = { setOf("com.example.other") },
            essentialReader = { emptySet() }
        )
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "packageScopeReader", packageReader)
        setField(blocker, "overrideState", overrideState)
        onMain { invokePrivate(blocker, "refreshPackageScope") }
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithSpentTargetAllowance())

        // The target rule has consumed its direct allowance, but its guardian remainder keeps the
        // app open. A global rule becomes active at the grant's scheduled expiry, while the app
        // remains visible and no new window event is delivered.
        sendWindowEventOnMain(blocker)
        awaitQuiescent(blocker)
        assertTrue("the target rule's guardian remainder must keep the app open", overlay.shown.isEmpty())
        assertTrue(
            "initial guardian remainder must schedule a callback " +
                "(scheduled=${scheduledKeys(blocker)})",
            awaitCondition {
                scheduledKeys(blocker).isNotEmpty()
            }
        )
        val globalStartMinute = activeBoundary.hour * 60 + activeBoundary.minute
        val snapshotWithFutureGlobalDeny = snapshotWithTargetAndGlobalDeny().let { snapshot ->
            snapshot.copy(
                appRules = snapshot.appRules.map { rule ->
                    if (rule.id == "global") {
                        rule.copy(
                            timeRanges = listOf(
                                AppRuleTimeRange(
                                    startMinute = globalStartMinute,
                                    endMinute = globalStartMinute + 60
                                )
                            )
                        )
                    } else {
                        rule
                    }
                }
            )
        }
        coordinator.accept(snapshotWithFutureGlobalDeny)
        setField(blocker, "lifecycleGeneration", java.util.concurrent.atomic.AtomicLong(1L))
        publishInstalledRuntime(blocker, 0L)
        awaitQuiescent(blocker)
        assertTrue("runtime publication alone must not open approval", overlay.shown.isEmpty())

        // Main applies the publication's recheck plan and registers the wake again with a new token.
        // Read the registration only after main settles, or the wake fires with a token the blocker
        // already replaced and is dropped.
        fakeScheduler.deliverWakesOnMain(blocker)
        awaitQuiescent(blocker)
        val scheduledWake = checkNotNull(fakeScheduler.getScheduled(PACKAGE)) {
            "the guardian expiry must remain scheduled after runtime publication"
        }
        assertTrue(
            "the scheduled wake must land on or after the future global rule boundary " +
                "(wake=${scheduledWake.dueAtWallClockMs}, boundary=${activeBoundary.toInstant().toEpochMilli()})",
            scheduledWake.dueAtWallClockMs >= activeBoundary.toInstant().toEpochMilli()
        )
        fakeScheduler.advanceTimeTo(
            wallClockMs = scheduledWake.dueAtWallClockMs,
            elapsedRealtimeMs = scheduledWake.effectiveDueElapsedMs
        )
        // A wake that main registers while the clock moves is already due and the fake never
        // fires it, so fire what is due once main settles. Production fires it at once.
        fakeScheduler.fireDueWakesWhenQuiescent(blocker)

        assertTrue(
            "the scheduled recheck must cover the app for the newly active global denial " +
                "(scheduled=${scheduledKeys(blocker)})",
            awaitCondition { overlay.shown.isNotEmpty() }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun scheduledRecheckDoesNotLockAfterARealForegroundSwitch() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val now = System.currentTimeMillis()
        val grantedMillis = 2_000L
        val scheduler = FakeWakeScheduler(
            initialWallClockMs = now,
            initialElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        val blocker = AppRuleBlocker(wakeScheduler = scheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            wallClockMsProvider = { scheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { scheduler.currentElapsedRealtimeMs }
        }
        scheduler.deliverWakesOnMain(blocker)
        val useDayId = ConfigurableUseDayCalculator().idAt(now)
        val repository = EmptySessionRepository(
            sessions = listOf(
                ForegroundSession(
                    useDayId = useDayId,
                    packageName = PACKAGE,
                    startedAtMs = now - 60_000L,
                    endedAtMs = now
                )
            )
        )
        val overrideState = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(useDayId),
            "target",
            useDayId,
            grantedMillis = grantedMillis,
            grantedAtMs = now
        )
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        setField(blocker, "overrideState", overrideState)
        // The screen sees one app at a time, so the test moves the screen from A to B between events.
        val onScreen = java.util.concurrent.atomic.AtomicReference(PACKAGE)
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = onScreen.get()) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(onScreen.get()),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithSpentTargetAllowance())

        // A remains allowed only by the short guardian remainder, so its boundary is scheduled.
        sendWindowEventOnMain(blocker, PACKAGE)
        assertTrue(
            "A must have a scheduled recheck before the switch, or the rest proves nothing " +
                "(scheduled=${scheduler.scheduledKeys()})",
            awaitCondition { scheduler.hasScheduled(PACKAGE) }
        )
        // The real event for B makes A not visible. The worker then cancels A's registration
        // (ForegroundEvidenceModule DIFFERENT_ACTIVE_ROOT, then applyRecheckPlan with no plan).
        onScreen.set(OTHER_PACKAGE)
        sendWindowEventOnMain(blocker, OTHER_PACKAGE)
        assertTrue(
            "switching to B must drop A's scheduled recheck (scheduled=${scheduler.scheduledKeys()})",
            awaitCondition { !scheduler.hasScheduled(PACKAGE) }
        )
        // Even if the old boundary time passes, nothing for A is left to lock the screen.
        scheduler.advanceWhenQuiescent(blocker, grantedMillis)

        assertTrue(
            "a scheduled callback for an old foreground app must not lock after switching apps",
            overlay.shown.isEmpty()
        )
        destroyOnMain(blocker)
    }

    @Test
    fun essentialOverlayClearsForegroundEvidenceAndDoesNotReevaluateTheTarget() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val scheduler = FakeWakeScheduler(
            initialWallClockMs = System.currentTimeMillis(),
            initialElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        val blocker = AppRuleBlocker(wakeScheduler = scheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            wallClockMsProvider = { scheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { scheduler.currentElapsedRealtimeMs }
        }
        scheduler.deliverWakesOnMain(blocker)
        installObservation(blocker, emptyWindowObservation({ true }, { false }))
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val shows = java.util.concurrent.atomic.AtomicInteger(0)
        val overlay = installRecordingBlockOverlay(blocker, onShow = { shows.incrementAndGet() })
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        // The first real denial covers the app. Curbox's own package is an essential overlay and
        // must suspend the old target foreground evidence before any queued callback can run.
        sendWindowEventOnMain(blocker, PACKAGE)
        assertTrue(awaitCondition { overlay.isCovered(PACKAGE) })
        awaitQuiescent(blocker)
        // Every denied evaluation shows the cover again, so this count moves with each one.
        val showsBeforeEssential = shows.get()
        assertTrue(showsBeforeEssential > 0)
        sendWindowEventOnMain(blocker, service.packageName)
        awaitQuiescent(blocker)
        assertEquals(
            "an essential overlay event must not re-evaluate the target from stale evidence",
            showsBeforeEssential,
            shows.get()
        )

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        assertTrue(
            "the recheck must be registered, or the wake below proves nothing",
            scheduler.hasScheduled(PACKAGE)
        )
        // The blocker registers its own recovery wake for the same key after this one, so count
        // deliveries instead of asking whether the key is still scheduled.
        val wakesDelivered = java.util.concurrent.atomic.AtomicInteger(0)
        val deliverToMain = checkNotNull(scheduler.onWake)
        scheduler.onWake = { key, token ->
            if (key == PACKAGE) wakesDelivered.incrementAndGet()
            deliverToMain(key, token)
        }
        // The virtual clock reaches the due time, so the wake is delivered to main. Quiescence
        // then drains whatever that wake handed back to the worker.
        scheduler.advanceWhenQuiescent(blocker, 1_000L)
        assertTrue("the wake must have been delivered", wakesDelivered.get() >= 1)

        assertEquals(
            "a wake after an essential overlay must not re-evaluate the target from stale evidence",
            showsBeforeEssential,
            shows.get()
        )
        assertTrue(noGuardianLaunch(service))
        destroyOnMain(blocker)
    }

    @Test
    fun essentialEventEvaluatesTargetIdentifiedByApplicationWindow() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = service.packageName) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker, service.packageName)

        assertTrue(
            "the target window must be evaluated even when an essential package emitted the event",
            awaitCondition { overlay.shown.size == 1 }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun essentialEventEvaluatesEveryDedupedApplicationWindowPackage() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val shows = CopyOnWriteArrayList<String>()
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = service.packageName) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = linkedSetOf(PACKAGE, OTHER_PACKAGE, PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker, onShow = { shows.add(it) })
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker, service.packageName)

        assertTrue(
            "an essential event must evaluate every distinct direct application window",
            awaitCondition { shows.size >= 2 }
        )
        awaitQuiescent(blocker)
        assertEquals(listOf(OTHER_PACKAGE, PACKAGE), shows.sorted())
        assertTrue(
            "every denied application window package must be covered",
            awaitCondition { overlay.shown.toSet() == setOf(PACKAGE, OTHER_PACKAGE) }
        )
        assertEquals(2, overlay.shown.size)
        destroyOnMain(blocker)
    }

    @Test
    fun overlayEvaluationUsesEveryPackageFromTheOriginalWindowSnapshot() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        var windowSnapshotReads = 0
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = service.packageName) },
                windows = {
                    windowSnapshotReads++
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = if (windowSnapshotReads == 1) {
                            linkedSetOf(PACKAGE, OTHER_PACKAGE)
                        } else {
                            emptySet()
                        },
                        hasApplicationWindow = windowSnapshotReads == 1,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker, service.packageName)

        // The second window read is empty, so only the first one can name the two packages.
        assertTrue(
            "both packages of the original overlay observation must be covered",
            awaitCondition { overlay.shown.size == 2 }
        )
        awaitQuiescent(blocker)
        assertEquals(setOf(PACKAGE, OTHER_PACKAGE), overlay.shown.toSet())
        destroyOnMain(blocker)
    }

    @Test
    fun differentReliableActiveRootReplacesTheEventPackageWithoutRecapture() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        var activeRootReads = 0
        val fakeScheduler = FakeWakeScheduler()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = {
                    activeRootReads++
                    AppRuleBlocker.ActiveWindowSnapshot(
                        packageName = if (activeRootReads == 1) OTHER_PACKAGE else PACKAGE
                    )
                },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = emptySet(),
                        hasApplicationWindow = false,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())
        onMain {
            invokePrivate(
                blocker,
                "applyRecheckPlan",
                RecheckPlanUpdate(
                    sourceOrderIdentity = SourceOrderIdentity(1L),
                    lifecycleGeneration = LifecycleGeneration(1L),
                    acceptedRuntimeRevision = RuntimeRevision(0L),
                    packageName = PACKAGE,
                    plan = AppRuleRecheckPlan(
                        delayMillis = 60_000L,
                        maxDelayMillis = 60_000L,
                        dueAtWallClockMs = System.currentTimeMillis() + 60_000L
                    )
                )
            )
        }

        sendWindowEventOnMain(blocker, PACKAGE)

        assertTrue(
            "the active root must be covered",
            awaitCondition { overlay.isCovered(OTHER_PACKAGE) }
        )
        awaitQuiescent(blocker)
        assertEquals(
            "the event package is no longer in front, so only the active root is covered",
            listOf(OTHER_PACKAGE),
            overlay.shown.toList()
        )
        assertTrue(
            "the not-visible event outcome must cancel its existing boundary",
            PACKAGE !in scheduledKeys(blocker)
        )
        destroyOnMain(blocker)
    }

    @Test
    fun essentialRootAndReconnectProcessVisibleTargetAndKeepItCovered() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        var nowMs = 10_000L
        var activePackage = PACKAGE
        val shows = CopyOnWriteArrayList<String>()
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            wallClockMsProvider = { nowMs }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = activePackage) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker, onShow = { shows += it })
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        sendWindowEventOnMain(blocker, PACKAGE)
        awaitQuiescent(blocker)
        activePackage = service.packageName
        nowMs += 2_000L
        sendWindowEventOnMain(blocker, service.packageName)
        awaitQuiescent(blocker)
        nowMs += 2_000L
        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }

        assertTrue(awaitCondition { shows.size >= 3 })
        awaitQuiescent(blocker)
        // Each of the three looks at the screen finds the denied app and covers it again.
        assertEquals(List(3) { PACKAGE }, shows.toList())
        assertTrue("essential and reconnect observations must keep the target covered", overlay.isCovered(PACKAGE))
        assertTrue(noGuardianLaunch(service))
        destroyOnMain(blocker)
    }

    @Test
    fun guardianLifecycleSignalsOpenAndCloseOnlyAffectTheMatchingPackage() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val blocker = AppRuleBlocker()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "setupReady", true)
        val connectionId = "guardian-connection-current"
        setField(blocker, "serviceConnectionId", connectionId)
        val receiver = getField(blocker, "guardianReceiver") as android.content.BroadcastReceiver
        fun send(
            action: String,
            packageName: String,
            requestId: String,
            previousRequestId: String? = null
        ) = onMain {
            receiver.onReceive(
                service,
                guardianLifecycleIntent(action, packageName, requestId, connectionId, previousRequestId)
            )
        }
        fun open(packageName: String, requestId: String, previousRequestId: String? = null) =
            send(GuardianApprovalActivity.INTENT_ACTION_OPENED, packageName, requestId, previousRequestId)
        fun close(packageName: String, requestId: String) =
            send(GuardianApprovalActivity.INTENT_ACTION_CLOSED, packageName, requestId)
        // A new screen that names no screen to replace is registered only while no screen is open.
        // So a silent answer to such a probe shows the current screen is still open.
        fun probe(requestId: String) = open(PACKAGE, requestId)

        open(PACKAGE, "current")
        assertEquals(listOf("current"), registeredScreens(service))

        open(PACKAGE, "stale")
        open(OTHER_PACKAGE, "current")
        close(OTHER_PACKAGE, "current")
        probe("probe-after-other-package")
        assertEquals(listOf("current"), registeredScreens(service))

        open(PACKAGE, "replacement", previousRequestId = "current")
        assertEquals(listOf("current", "replacement"), registeredScreens(service))

        close(PACKAGE, "current")
        probe("probe-after-old-close")
        assertEquals(listOf("current", "replacement"), registeredScreens(service))

        close(PACKAGE, "replacement")
        probe("after-close")
        assertEquals(listOf("current", "replacement", "after-close"), registeredScreens(service))
        destroyOnMain(blocker)
    }

    @Test
    fun aNewGuardianScreenIsRegisteredAfterTheScreenProcessDies() = withGuardianScreens { screens ->
        val process = FakeScreenProcess()
        screens.reportOpened("dead", process)

        screens.die(process)
        screens.reportOpened("next", FakeScreenProcess())

        assertEquals(listOf("dead", "next"), registeredScreens(screens.service))
    }

    @Test
    fun aLateDeathOfAReplacedOrClosedScreenProcessKeepsTheCurrentScreenOpen() =
        withGuardianScreens { screens ->
            val replaced = FakeScreenProcess()
            val closed = FakeScreenProcess()
            screens.reportOpened("replaced", replaced)
            screens.reportOpened("closed", closed, previousRequestId = "replaced")

            screens.die(replaced)
            screens.reportOpened("probe-after-replaced", null)
            assertEquals(listOf("replaced", "closed"), registeredScreens(screens.service))

            screens.send(
                guardianLifecycleIntent(
                    GuardianApprovalActivity.INTENT_ACTION_CLOSED,
                    PACKAGE,
                    "closed",
                    screens.connectionId
                )
            )
            screens.reportOpened("current", FakeScreenProcess())
            screens.die(closed)
            screens.reportOpened("probe-after-closed", null)
            assertEquals(listOf("replaced", "closed", "current"), registeredScreens(screens.service))
        }

    @Test
    fun aScreenWhoseProcessIsAlreadyDeadIsNotRegisteredAndDoesNotBlockTheNextOne() =
        withGuardianScreens { screens ->
            screens.reportOpened("gone", FakeScreenProcess(alive = false))
            screens.reportOpened("next", FakeScreenProcess())

            assertEquals(listOf("next"), registeredScreens(screens.service))
        }

    @Test
    fun theOldProcessDeathKeepsAScreenThatReturnedFromANewProcess() =
        withGuardianScreens { screens ->
            val old = FakeScreenProcess()
            screens.reportOpened("same", old)
            screens.reportOpened("same", FakeScreenProcess())

            screens.die(old)
            screens.reportOpened("probe", null)

            assertEquals(listOf("same", "same"), registeredScreens(screens.service))
        }

    @Test
    fun accumulatedApprovalReceiverKeepsTheReceiptAcrossConfirmationRetry() =
        assertApprovalReceiverKeepsReceiptAcrossRetry(
            GuardianApprovalWorkReceipt.Grant(
                grant = GuardianApprovalGrantReceipt(
                    ruleId = "usage",
                    useDayId = "2026-10-07",
                    grantedAtMs = 1_791_360_000_000L,
                    grantedMillis = 15 * 60_000L
                ),
                origin = GuardianApprovalGrantOrigin.ACCUMULATED_POOL,
                useDayGenerationStartedAtMs = 1_791_360_000_000L
            )
        )

    @Test
    fun skipApprovalReceiverKeepsTheReceiptAcrossConfirmationRetry() =
        assertApprovalReceiverKeepsReceiptAcrossRetry(
            GuardianApprovalWorkReceipt.RuleSkip(
                ruleId = "usage",
                useDayId = "2026-10-07",
                skipFromMs = 1_791_360_000_000L,
                skipUntilMs = 1_791_360_900_000L,
                useDayGenerationStartedAtMs = 1_791_360_000_000L
            )
        )

    @Test
    fun currentScreenRejectsCommandsFromAnOldServiceConnection() {
        val nowMs = System.currentTimeMillis()
        val oldConnectionId = "guardian-connection-old"
        withConnectedBlocker(nowMs, Settings(appRuleSnapshot = snapshotWithGlobalDeny().normalized())) { connected ->
            val service = connected.service
            val connectionId = connected.connectionId
            fun send(action: String, requestId: String, fromConnectionId: String) = connected.send(
                guardianLifecycleIntent(action, PACKAGE, requestId, fromConnectionId)
            )
            fun stateRequests() = service.sentBroadcasts.filter {
                it.action == GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST
            }.map { it.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID) }
            fun sendStoredApproval(checkId: String, fromConnectionId: String) = connected.send(
                approvalCheckIntent(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED,
                    screenRequestId = "live",
                    operationId = "operation",
                    checkId = checkId,
                    receipt = GuardianApprovalWorkReceipt.Grant(
                        grant = GuardianApprovalGrantReceipt(
                            ruleId = "global",
                            useDayId = ConfigurableUseDayCalculator().idAt(nowMs),
                            grantedAtMs = nowMs,
                            grantedMillis = 10 * 60_000L
                        ),
                        origin = GuardianApprovalGrantOrigin.DIRECT,
                        useDayGenerationStartedAtMs = 0L
                    ),
                    connectionId = fromConnectionId
                )
            )
            fun answeredChecks() = service.sentBroadcasts.filter {
                it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT
            }.map { it.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID) }
            val requestsForConnecting = stateRequests()

            send(GuardianApprovalActivity.INTENT_ACTION_OPENED, "live", connectionId)
            assertEquals(listOf("live"), registeredScreens(service))
            assertEquals(requestsForConnecting, stateRequests())

            // The old connection is not registered again. It is told the current connection.
            send(GuardianApprovalActivity.INTENT_ACTION_OPENED, "live", oldConnectionId)
            assertEquals(listOf("live"), registeredScreens(service))
            assertEquals(requestsForConnecting + connectionId, stateRequests())

            // Its close is ignored: a new screen is not registered while the live one is open.
            send(GuardianApprovalActivity.INTENT_ACTION_CLOSED, "live", oldConnectionId)
            send(GuardianApprovalActivity.INTENT_ACTION_OPENED, "probe", connectionId)
            assertEquals(listOf("live"), registeredScreens(service))

            // Its approval check is ignored too. An accepted one would be answered and would
            // also keep the current check out while it runs.
            sendStoredApproval("old-check", oldConnectionId)
            sendStoredApproval("current-check", connectionId)
            assertTrue(awaitCondition { "current-check" in answeredChecks() })
            awaitQuiescent(connected.blocker)
            assertEquals(listOf("current-check"), answeredChecks())

            // The same close from the current connection does close it.
            send(GuardianApprovalActivity.INTENT_ACTION_CLOSED, "live", connectionId)
            send(GuardianApprovalActivity.INTENT_ACTION_OPENED, "next", connectionId)
            assertEquals(listOf("live", "next"), registeredScreens(service))
        }
    }

    private fun assertApprovalReceiverKeepsReceiptAcrossRetry(
        receipt: GuardianApprovalWorkReceipt
    ) {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val blocker = AppRuleBlocker()
        val queuedDispatcher = QueuedDispatcher()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "setupReady", true)
        setField(blocker, "scope", CoroutineScope(SupervisorJob() + queuedDispatcher))
        (getField(blocker, "lifecycleGeneration") as AtomicLong).set(1L)

        val screenRequestId = "screen-$PACKAGE"
        val operationId = "operation-${receipt::class.simpleName}"
        val firstCheckId = "check-1"
        val retryCheckId = "check-2"
        val generation = LifecycleGeneration(1L)
        setField(blocker, "serviceConnectionId", TEST_GUARDIAN_CONNECTION_ID)
        val coordinator = getField(blocker, "guardianApprovalCoordinator")
            as GuardianApprovalCoordinator
        assertTrue(onMain { coordinator.openScreen(screenRequestId, PACKAGE, generation) })
        val receiver = getField(blocker, "guardianReceiver") as android.content.BroadcastReceiver

        onMain {
            receiver.onReceive(
                service,
                approvalCheckIntent(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED,
                    screenRequestId = screenRequestId,
                    operationId = operationId,
                    checkId = firstCheckId,
                    receipt = receipt,
                    connectionId = TEST_GUARDIAN_CONNECTION_ID
                )
            )
        }

        assertEquals(
            GuardianApprovalCoordinator.Confirmation(
                operationId = operationId,
                checkId = firstCheckId,
                receipt = receipt,
                phase = GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
            ),
            coordinator.currentOwnerOnMain()?.confirmation
        )
        assertTrue(
            onMain {
                coordinator.timeOutConfirmation(
                    GuardianApprovalCoordinator.CheckIdentity(
                        screenRequestId = screenRequestId,
                        operationId = operationId,
                        checkId = firstCheckId,
                        lifecycleGeneration = generation
                    )
                )
            }
        )

        onMain {
            receiver.onReceive(
                service,
                approvalCheckIntent(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY,
                    screenRequestId = screenRequestId,
                    operationId = operationId,
                    checkId = retryCheckId,
                    receipt = receipt,
                    connectionId = TEST_GUARDIAN_CONNECTION_ID
                )
            )
        }
        assertEquals(
            GuardianApprovalCoordinator.Confirmation(
                operationId = operationId,
                checkId = retryCheckId,
                receipt = receipt,
                phase = GuardianApprovalCoordinator.ConfirmationPhase.CHECKING
            ),
            coordinator.currentOwnerOnMain()?.confirmation
        )

        onMain {
            receiver.onReceive(
                service,
                approvalCheckIntent(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY,
                    screenRequestId = screenRequestId,
                    operationId = operationId,
                    checkId = retryCheckId,
                    receipt = receipt,
                    connectionId = TEST_GUARDIAN_CONNECTION_ID
                )
            )
        }
        assertEquals(
            "a duplicate retry must not replace or complete the current request",
            retryCheckId,
            coordinator.currentOwnerOnMain()?.confirmation?.checkId
        )
        destroyOnMain(blocker)
    }

    /** The screen requests the service acknowledged, in order. */
    private fun registeredScreens(service: RecordingService): List<String?> =
        service.sentBroadcasts
            .filter { it.action == GuardianApprovalActivity.INTENT_ACTION_SCREEN_REGISTERED }
            .map { it.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID) }

    private fun openGuardianOwnerForTest(
        blocker: AppRuleBlocker,
        packageName: String,
        screenRequestId: String,
        connectionId: String
    ) {
        setField(blocker, "serviceConnectionId", connectionId)
        val generation = (getField(blocker, "lifecycleGeneration") as AtomicLong)
            .get().coerceAtLeast(1L)
        val coordinator = getField(blocker, "guardianApprovalCoordinator")
            as GuardianApprovalCoordinator
        assertTrue(
            onMain {
                coordinator.openScreen(
                    screenRequestId,
                    packageName,
                    LifecycleGeneration(generation)
                )
            }
        )
    }

    /** The coordinator is main thread only, so a test reads it the way the service does. */
    private fun GuardianApprovalCoordinator.currentOwnerOnMain() = onMain { currentOwner() }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queued.addLast(block)
        }
    }

    @Test
    fun guardianClosedWithInterruptedReasonPostsRecheck() {
        assertCoversSoonAfterGuardianClose(
            "an interrupted close must check the screen again and cover the denied app",
            GuardianApprovalActivity.REASON_INTERRUPTED
        )
        assertFalse(
            "a confirmed close needs no new check",
            afterGuardianClose(GuardianApprovalActivity.REASON_CONFIRMED).covered
        )
    }

    private fun assertCoversSoonAfterGuardianClose(message: String, closeReason: String) {
        val result = afterGuardianClose(closeReason)
        assertTrue(message, result.covered)
        assertTrue(
            "$message before the user notices (delays=${result.checkDelaysMs})",
            result.checkDelaysMs.any { it <= MAX_NOTICEABLE_DELAY_MS }
        )
    }

    private class GuardianCloseResult(val covered: Boolean, val checkDelaysMs: List<Long>)

    /**
     * Closes an open guardian screen over a denied app with [closeReason], runs the screen checks
     * the close posted, and reports whether the app ended up covered and how long each of those
     * checks was to wait. No window event is sent.
     */
    private fun afterGuardianClose(closeReason: String): GuardianCloseResult {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val postedChecks = CopyOnWriteArrayList<Pair<Runnable, Long>>()
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed =
                { runnable, delayMs -> postedChecks.add(runnable to delayMs) }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val snapshots = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        snapshots.accept(snapshotWithGlobalDeny())
        val requestId = "guardian-close"
        openGuardianOwnerForTest(blocker, PACKAGE, requestId, TEST_GUARDIAN_CONNECTION_ID)
        val receiver = getField(blocker, "guardianReceiver") as android.content.BroadcastReceiver
        val checksPostedBeforeClose = postedChecks.size

        onMain {
            receiver.onReceive(
                service,
                guardianLifecycleIntent(
                    GuardianApprovalActivity.INTENT_ACTION_CLOSED,
                    PACKAGE,
                    requestId,
                    TEST_GUARDIAN_CONNECTION_ID
                ).putExtra(GuardianApprovalActivity.EXTRA_CLOSE_REASON, closeReason)
            )
        }
        val closeDelaysMs = postedChecks.drop(checksPostedBeforeClose).map { it.second }
        postedChecks.forEach { (check, _) -> onMain { check.run() } }
        awaitQuiescent(blocker)
        val covered = overlay.isCovered(PACKAGE)
        destroyOnMain(blocker)
        return GuardianCloseResult(covered, closeDelaysMs)
    }

    @Test
    fun directGrantKeepsUnrelatedNightDenialOnTheCurrentGuardianScreen() {
        val nowMs = System.currentTimeMillis()
        val useDayId = ConfigurableUseDayCalculator().idAt(nowMs)
        val targetGroup = AppRuleAppGroup("target", "Target", listOf(PACKAGE))
        val usageRule = AppRule(
            id = "usage",
            name = "Usage limit",
            weekdays = (0..6).toSet(),
            startMinute = 0,
            endMinute = 0,
            scope = AppRuleScope.forGroup(targetGroup.id),
            allowedMinutes = 0
        )
        val nightRule = AppRule(
            id = "night",
            name = "Night restriction",
            weekdays = (0..6).toSet(),
            startMinute = 0,
            endMinute = 0,
            scope = AppRuleScope(includeAllApps = true),
            allowedMinutes = 0,
            guardianExtraTimeAllowed = false
        )
        val grant = GuardianApprovalGrantReceipt(
            ruleId = "usage",
            useDayId = useDayId,
            grantedAtMs = nowMs,
            grantedMillis = 10 * 60_000L
        )
        val grantedOverrides = AppRuleGuardianOverrides.grant(
            state = AppRuleOverrideState(useDayId = useDayId),
            ruleId = grant.ruleId,
            useDayId = useDayId,
            grantedMillis = grant.grantedMillis,
            grantedAtMs = nowMs
        )
        val screenRequestId = "screen-direct-grant"
        fun dismissals(service: RecordingService) = service.sentBroadcasts.filter {
            it.action == GuardianApprovalActivity.INTENT_ACTION_AUTO_DISMISS
        }

        /** A denied or allowed app in front with its grant stored, then its screen opens. */
        fun openScreenOverApp(rules: List<AppRule>, check: (ConnectedBlocker) -> Unit) =
            withConnectedBlocker(
                nowMs = nowMs,
                settings = Settings(
                    appRuleSnapshot = AppRuleSnapshot(appGroups = listOf(targetGroup), appRules = rules)
                        .normalized(),
                    appRuleOverrideState = grantedOverrides
                ),
                check = check
            )

        fun ConnectedBlocker.openScreen() = send(
            guardianLifecycleIntent(
                GuardianApprovalActivity.INTENT_ACTION_OPENED,
                PACKAGE,
                screenRequestId,
                connectionId
            )
        )

        // Without the night rule the grant opens the app, so this setup does dismiss a screen.
        openScreenOverApp(listOf(usageRule)) { connected ->
            connected.openScreen()
            assertTrue(awaitCondition { dismissals(connected.service).isNotEmpty() })
        }

        openScreenOverApp(listOf(usageRule, nightRule)) { connected ->
            val overlay = connected.overlay
            assertTrue(awaitCondition { overlay.isCovered(PACKAGE) })
            // The denial itself opens one guardian screen. That is the screen the grant was made on.
            assertTrue(awaitCondition { connected.openedScreens.size == 1 })
            connected.openScreen()
            connected.send(
                approvalCheckIntent(
                    action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED,
                    screenRequestId = screenRequestId,
                    operationId = "direct-grant",
                    checkId = "direct-check",
                    receipt = GuardianApprovalWorkReceipt.Grant(
                        grant = grant,
                        origin = GuardianApprovalGrantOrigin.DIRECT,
                        useDayGenerationStartedAtMs = 0L
                    ),
                    connectionId = connected.connectionId
                )
            )
            assertTrue(
                "the service must answer that another rule still denies the app",
                awaitCondition {
                    connected.service.sentBroadcasts.any {
                        it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                            it.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS) ==
                            GuardianApprovalActivity.CONFIRMATION_STATUS_REMAINING
                    }
                }
            )
            assertTrue(overlay.isCovered(PACKAGE))

            sendWindowEventOnMain(connected.blocker, PACKAGE)
            awaitQuiescent(connected.blocker)

            assertTrue(overlay.isCovered(PACKAGE))
            // A second entry would mean the cover was lifted and put back.
            assertEquals(listOf(PACKAGE), overlay.shown.toList())
            assertTrue("the current screen must stay open", dismissals(connected.service).isEmpty())
            assertEquals("the answer must not open another screen", 1, connected.openedScreens.size)
        }
    }

    @Test
    fun cancelledGuardianClosePostsANearTermForegroundRecheck() {
        assertCoversSoonAfterGuardianClose(
            "a cancelled close must check the screen again and cover the denied app",
            GuardianApprovalActivity.REASON_CANCELLED
        )
        assertFalse(
            "a confirmed close needs no new check",
            afterGuardianClose(GuardianApprovalActivity.REASON_CONFIRMED).covered
        )
    }

    @Test
    fun suspendedEvidenceResumesFromModuleVisibleOutcomeUnderEssentialRoot() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val fakeScheduler = FakeWakeScheduler(initialWallClockMs = TEN_AM_MS)
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { TEN_AM_MS }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = service.packageName) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        setField(blocker, "suspendedForegroundPackage", PACKAGE)
        setField(blocker, "foregroundEvidenceSuspended", true)
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        check(coordinator.accept(snapshotDenyingAllFromTenToOneMinutePast()))

        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }

        awaitQuiescent(blocker)

        assertTrue(
            "a visible package recovered from suspended evidence must be covered",
            overlay.isCovered(PACKAGE)
        )
        // Suspended evidence still gets covered but gets no boundary, so the alarm is what shows
        // that the evidence resumed.
        assertEquals(
            "the cover must be checked again when the deny window ends",
            TEN_AM_MS + 60_000L,
            fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        )
        destroyOnMain(blocker)
    }

    @Test
    fun suspendedEvidenceResumesOnlyFromTheMatchingModulePackageOutcome() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val fakeScheduler = FakeWakeScheduler()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        // Only the first read sees the screen. The checks that follow the resume then evaluate
        // nothing and leave no boundary, which would hide the recovery alarm.
        var screenReadable = true
        installObservation(
            blocker,
            scriptedObservation(
                active = {
                    AppRuleBlocker.ActiveWindowSnapshot(
                        packageName = OTHER_PACKAGE.takeIf { screenReadable }
                    )
                },
                windows = {
                    val readable = screenReadable
                    screenReadable = false
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = if (readable) {
                            linkedSetOf(OTHER_PACKAGE, PACKAGE)
                        } else {
                            emptySet()
                        },
                        hasApplicationWindow = readable,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        setField(blocker, "suspendedForegroundPackage", PACKAGE)
        setField(blocker, "foregroundEvidenceSuspended", true)

        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }
        awaitQuiescent(blocker)
        assertNull(fakeScheduler.getScheduled(PACKAGE))
        assertNull(fakeScheduler.getScheduled(OTHER_PACKAGE))

        onMain { blocker.onSchedulerWake() }

        // With nothing to read, the app to check again is the one the evidence resumed with.
        assertTrue(
            "the app from before the screen went off must be the one that resumed",
            awaitCondition { fakeScheduler.getScheduled(PACKAGE) != null }
        )
        awaitQuiescent(blocker)
        assertNull(
            "the app listed first must not take its place",
            fakeScheduler.getScheduled(OTHER_PACKAGE)
        )
        destroyOnMain(blocker)
    }

    @Test
    fun recentForegroundEvidenceSurvivesAStaleOtherApplicationWindow() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = System.currentTimeMillis(),
            initialElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
        }
        val windowReads = java.util.concurrent.atomic.AtomicInteger()
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                windows = {
                    windowReads.incrementAndGet()
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(OTHER_PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val now = System.currentTimeMillis()
        val useDayId = ConfigurableUseDayCalculator().idAt(now)
        val repository = EmptySessionRepository(
            sessions = listOf(
                ForegroundSession(
                    useDayId = useDayId,
                    packageName = PACKAGE,
                    startedAtMs = now - 60_000L,
                    // Keep the session open so the delayed check consumes the guardian remainder
                    // just as it would while the user remains in the app.
                    endedAtMs = null
                )
            )
        )
        val overrideState = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(useDayId),
            "target",
            useDayId,
            grantedMillis = 2_000L,
            grantedAtMs = now
        )
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(OTHER_PACKAGE))
        setField(blocker, "overrideState", overrideState)
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithSpentTargetAllowance())

        // The target was the last real foreground event, but the OEM window list now omits it.
        // A null active root must use the short recent-evidence window to run the real denial.
        sendWindowEventOnMain(blocker, PACKAGE)
        assertTrue(
            "the target allowance boundary must be scheduled before visibility recovery " +
                "(scheduled=${scheduledKeys(blocker)})",
            awaitCondition {
                scheduledKeys(blocker).isNotEmpty()
            }
        )
        fakeScheduler.deliverWakesOnMain(blocker)
        fakeScheduler.advanceWhenQuiescent(blocker, 4_500L)

        assertTrue(
            "a recent target event must not lose its expiration check to a stale other-app window " +
                "(covers=${overlay.shown.size}, windowsReads=${windowReads.get()}, " +
                "current=${getField(blocker, "currentForegroundPackage")}, " +
                "nowElapsed=${SystemClock.elapsedRealtime()}, " +
                "suspended=${getField(blocker, "foregroundEvidenceSuspended")}, " +
                "scheduled=${scheduledKeys(blocker)})",
            awaitCondition { overlay.shown.isNotEmpty() }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun recentForegroundEvidenceSurvivesWindowProviderException() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = System.currentTimeMillis(),
            initialElapsedRealtimeMs = SystemClock.elapsedRealtime()
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                windows = { error("transient OEM window provider failure") }
            )
        )
        val now = System.currentTimeMillis()
        val useDayId = ConfigurableUseDayCalculator().idAt(now)
        val repository = EmptySessionRepository(
            sessions = listOf(
                ForegroundSession(
                    useDayId = useDayId,
                    packageName = PACKAGE,
                    startedAtMs = now - 60_000L,
                    // The open session models the app remaining in the foreground while the
                    // guardian remainder expires.
                    endedAtMs = null
                )
            )
        )
        val overrideState = AppRuleGuardianOverrides.grant(
            AppRuleOverrideState(useDayId),
            "target",
            useDayId,
            grantedMillis = 2_000L,
            grantedAtMs = now
        )
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(OTHER_PACKAGE))
        setField(blocker, "overrideState", overrideState)
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithSpentTargetAllowance())

        // The application window provider fails for every bounded read and the active root is
        // unavailable. Recent real foreground evidence must still complete this boundary check.
        sendWindowEventOnMain(blocker, PACKAGE)
        assertTrue(
            "the target allowance boundary must survive the provider failure",
            awaitCondition {
                scheduledKeys(blocker).isNotEmpty()
            }
        )
        fakeScheduler.deliverWakesOnMain(blocker)
        fakeScheduler.advanceWhenQuiescent(blocker, 4_500L)

        assertTrue(
            "a provider exception must not lose the target expiration check",
            awaitCondition { overlay.shown.isNotEmpty() }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun reconnectEvaluatesKnownApplicationWindowsWithoutForegroundOrActiveRoot() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        // Model a fresh service connection: no event-derived package and no root, only known
        // application windows returned by AccessibilityService.getWindows().
        setField(blocker, "currentForegroundPackage", null)
        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }

        assertTrue(
            "known application windows must be checked after reconnect",
            awaitCondition { overlay.shown.isNotEmpty() }
        )
        destroyOnMain(blocker)
    }

    @Test
    fun splitScreenKnownWindowsKeepIndependentBoundaryJobsWhenOneRootIsUnknown() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        service.lastBackPressTimeStamp = 0L
        val fakeScheduler = FakeWakeScheduler()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                windows = {
                    // Model a split-screen snapshot where B has a readable root and A's root is null.
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(OTHER_PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = true,
                        applicationWindowCount = 2
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithSplitAllowances())

        // A delivered event establishes the recent foreground evidence. The reconciliation must
        // still evaluate B from the partial split-screen window list and retain both keyed jobs.
        sendWindowEventOnMain(blocker, PACKAGE)
        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }

        assertTrue(
            "split-screen reconciliation must publish both boundary jobs",
            awaitCondition {
                val scheduled = scheduledKeys(blocker)
                PACKAGE in scheduled && OTHER_PACKAGE in scheduled
            }
        )
        val scheduledPackages = scheduledKeys(blocker)
        assertTrue(
            "the current split-screen package must retain its boundary",
            PACKAGE in scheduledPackages
        )
        assertTrue(
            "the known second split-screen package must get its own boundary",
            OTHER_PACKAGE in scheduledPackages
        )
        destroyOnMain(blocker)
    }

    @Test
    fun oneCoalescedWakeProcessesIndependentDueDeadlinesWithExternalOutcomes() {
        val zone = ZoneId.systemDefault()
        val baseWallClockMs = ZonedDateTime.of(2026, 9, 7, 10, 0, 0, 0, zone)
            .toInstant()
            .toEpochMilli()
        val baseElapsedRealtimeMs = 10_000L
        val dueWallClockMs = baseWallClockMs + 60_000L
        val baseUseDayId = ConfigurableUseDayCalculator(zone = zone).idAt(baseWallClockMs)
        val targetRuleId = "independent-target-deadline"
        val otherRuleId = "independent-other-deadline"
        val baseLocalDateTime = ZonedDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(baseWallClockMs),
            zone
        )
        val weekday = baseLocalDateTime.dayOfWeek.value % 7
        val otherStartMinute = baseLocalDateTime.hour * 60 + baseLocalDateTime.minute + 1
        val snapshot = AppRuleSnapshot(
            appGroups = listOf(
                AppRuleAppGroup("target", "Target", listOf(PACKAGE)),
                AppRuleAppGroup("other", "Other", listOf(OTHER_PACKAGE))
            ),
            appRules = listOf(
                AppRule(
                    id = targetRuleId,
                    name = "Target allowance boundary",
                    weekdays = setOf(weekday),
                    scope = AppRuleScope.forGroup("target"),
                    allowedMinutes = 1,
                    timeRanges = listOf(AppRuleTimeRange(0, 0))
                ),
                AppRule(
                    id = otherRuleId,
                    name = "Other schedule boundary",
                    weekdays = setOf(weekday),
                    scope = AppRuleScope.forGroup("other"),
                    allowedMinutes = 2,
                    timeRanges = listOf(
                        AppRuleTimeRange(otherStartMinute, otherStartMinute + 1)
                    )
                )
            )
        )
        val repository = EmptySessionRepository(
            sessions = listOf(
                ForegroundSession(
                    id = 1L,
                    useDayId = baseUseDayId,
                    packageName = PACKAGE,
                    startedAtMs = baseWallClockMs
                ),
                ForegroundSession(
                    id = 2L,
                    useDayId = baseUseDayId,
                    packageName = OTHER_PACKAGE,
                    startedAtMs = baseWallClockMs
                )
            )
        )
        val service = RecordingService().also {
            it.attach(InstrumentationContext.context)
            it.lastBackPressTimeStamp = 0L
        }
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = baseWallClockMs,
            initialElapsedRealtimeMs = baseElapsedRealtimeMs
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler)
        val requiredPackages = setOf(PACKAGE, OTHER_PACKAGE)
        val shows = CopyOnWriteArrayList<String>()
        val visibleCallbacks = ArrayDeque<Runnable>()
        val overlay = installRecordingBlockOverlay(blocker, onShow = { shows += it })

        blocker.wallClockMsProvider = { fakeScheduler.currentWallClockMs }
        blocker.elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
        blocker.screenInteractiveProvider = { true }
        blocker.keyguardLockedProvider = { false }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = requiredPackages,
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false,
                        applicationWindowCount = requiredPackages.size
                    )
                }
            )
        )
        blocker.visibleApplicationCheckPostDelayed = { runnable, _ ->
            visibleCallbacks.addLast(runnable)
            true
        }
        blocker.visibleApplicationCheckRemoveCallbacks = {}

        setField(blocker, "service", service)

        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", requiredPackages)
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        check(coordinator.accept(snapshot)) { "deterministic split-screen snapshot was rejected" }

        fun dueAt(packageName: String) =
            fakeScheduler.getScheduled(packageName)?.dueAtWallClockMs

        try {
            // One real event carries both visible application windows. The worker derives one
            // independent boundary per package before any synthetic scheduler wake is delivered.
            sendWindowEventOnMain(blocker, PACKAGE)
            awaitQuiescent(blocker)
            assertTrue("no app is denied before its deadline", overlay.shown.isEmpty())
            assertEquals(baseWallClockMs + 60_000L, dueAt(PACKAGE))
            assertEquals(baseWallClockMs + 60_000L, dueAt(OTHER_PACKAGE))
            val initialTokens = requiredPackages.sorted().associateWith { packageName ->
                scheduledAlarmToken(blocker, packageName)
            }
            assertEquals(
                "independent packages must have distinct keyed scheduler tokens",
                requiredPackages.size,
                initialTokens.values.toSet().size
            )

            fakeScheduler.currentWallClockMs = dueWallClockMs
            fakeScheduler.currentElapsedRealtimeMs = baseElapsedRealtimeMs + 60_000L

            // Deliver both keyed alarm tokens through the production receiver before the posted
            // screen check runs.
            val schedulerWakeReceiver =
                getField(blocker, "schedulerWakeReceiver") as android.content.BroadcastReceiver
            val wakeOrder = initialTokens.keys.sorted()
            val firstPackage = wakeOrder.first()
            val secondPackage = wakeOrder.last()
            val checksPostedBeforeWakes = visibleCallbacks.size
            fun deliverSchedulerWake(packageName: String) {
                onMain {
                    schedulerWakeReceiver.onReceive(
                        service,
                        Intent("neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE")
                            .putExtra(
                                "neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE",
                                packageName
                            )
                            .putExtra(
                                "neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN",
                                initialTokens.getValue(packageName)
                            )
                    )
                }
            }
            deliverSchedulerWake(firstPackage)
            assertTrue(
                "first receiver delivery must remove only its keyed registration",
                !scheduledKeys(blocker).contains(firstPackage) &&
                    scheduledKeys(blocker).contains(secondPackage)
            )
            deliverSchedulerWake(secondPackage)
            assertTrue(
                "both receiver deliveries must remove both keyed registrations",
                requiredPackages.none { packageName ->
                    scheduledKeys(blocker).contains(packageName)
                }
            )
            awaitQuiescent(blocker)
            assertTrue("the receiver must not decide before the screen check", shows.isEmpty())
            assertEquals(
                "two due wakes must share one screen check",
                checksPostedBeforeWakes + 1,
                visibleCallbacks.size
            )

            runPostedChecks(blocker, visibleCallbacks)

            assertEquals(
                "only the target's used up allowance may cover an app",
                listOf(PACKAGE),
                overlay.shown.toList()
            )
            assertEquals(
                "the other package's next allowance boundary was lost",
                baseWallClockMs + 120_000L,
                dueAt(OTHER_PACKAGE)
            )
            assertTrue(noGuardianLaunch(service))
        } finally {
            destroyOnMain(blocker)
        }
    }

    @Test
    fun packageLessUnknownSlotRetriesObservationThreeTimesThenStops() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val queued = ArrayDeque<Runnable>()
        val shows = CopyOnWriteArrayList<String>()
        val fakeScheduler = FakeWakeScheduler()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                queued.addLast(runnable)
                true
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(OTHER_PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = true,
                        applicationWindowCount = 2
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker, onShow = { shows += it })
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(OTHER_PACKAGE))

        // The known app is denied, so every read of the screen shows its cover once more.
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }
        runPostedChecks(blocker, queued)

        assertEquals(
            "the first read and three retries, then no more",
            List(4) { OTHER_PACKAGE },
            shows.toList()
        )
        destroyOnMain(blocker)
    }

    @Test
    fun schedulerPostFailureRetainsBoundaryState() {
        listOf(false, true).forEach { throws ->
            val service = RecordingService().also { it.attach(InstrumentationContext.context) }
            var postAttempted = false
            var wallClockMs = 1_000_000L
            var elapsedRealtimeMs = 5_000L
            val fakeScheduler = FakeWakeScheduler(
                initialWallClockMs = wallClockMs,
                initialElapsedRealtimeMs = elapsedRealtimeMs
            )
            val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
                wallClockMsProvider = { wallClockMs }
                elapsedRealtimeMsProvider = { elapsedRealtimeMs }
                visibleApplicationCheckPostDelayed = { _, _ ->
                    postAttempted = true
                    if (throws) error("scheduler post failed")
                    false
                }
            }
            setField(blocker, "service", service)
            installRecordingBlockOverlay(blocker)
            setField(blocker, "setupReady", true)

            onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
            onMain {
                invokePrivate(
                    blocker,
                    "postVisibleApplicationCheck",
                    0L,
                    0L,
                    ObservationKind.REFRESH,
                    0
                )
            }

            check(postAttempted) { "the screen check was never posted" }
            assertEquals(
                "failed posts must retain the package boundary",
                wallClockMs + 1_000L,
                fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
            )
            destroyOnMain(blocker)
        }
    }

    @Test
    fun schedulerPostFailureRearmsAndEventuallyExecutesWithoutRunningBeforeWallDeadline() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val wallClockMs = 1_000_000L
        val elapsedRealtimeMs = 5_000L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val visibleCallbacks = ArrayDeque<Runnable>()
        var postsFail = true
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                if (!postsFail) visibleCallbacks.addLast(runnable)
                !postsFail
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        val firstToken = scheduledAlarmToken(blocker)

        // An alarm delivered early must retain its absolute due time after all handler posts fail.
        fakeScheduler.currentWallClockMs += 750L
        fakeScheduler.currentElapsedRealtimeMs += 750L
        val receiver = getField(blocker, "schedulerWakeReceiver") as android.content.BroadcastReceiver
        onMain {
            receiver.onReceive(
                service,
                Intent("neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE")
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE", PACKAGE)
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN", firstToken)
            )
        }

        postsFail = false
        runPostedChecks(blocker, visibleCallbacks)

        assertTrue("nothing may be decided before the deadline", overlay.shown.isEmpty())
        assertEquals(
            "failed posts must re-arm the original wall-clock deadline",
            wallClockMs + 1_000L,
            fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        )

        // The wake is delivered on main and the asserts below need it settled, so advance inside main.
        onMain { fakeScheduler.advanceTimeBy(249L) }
        runPostedChecks(blocker, visibleCallbacks)
        assertTrue("the retained boundary must not run before its wall deadline", overlay.shown.isEmpty())
        onMain { fakeScheduler.advanceTimeBy(1L) }
        runPostedChecks(blocker, visibleCallbacks)

        assertEquals(
            "the recovered boundary must cover the denied app at its deadline",
            listOf(PACKAGE),
            overlay.shown.toList()
        )
        destroyOnMain(blocker)
    }

    @Test
    fun schedulerPostFailureRefreshesExpiredRelativeRecoveryDue() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val wallClockMs = 1_000_000L
        val elapsedRealtimeMs = 5_000L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val visibleCallbacks = ArrayDeque<Runnable>()
        var postsFail = true
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                if (!postsFail) visibleCallbacks.addLast(runnable)
                !postsFail
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        val token = scheduledAlarmToken(blocker)
        fakeScheduler.currentWallClockMs += 1_500L
        fakeScheduler.currentElapsedRealtimeMs += 1_500L
        val receiver = getField(blocker, "schedulerWakeReceiver") as android.content.BroadcastReceiver
        onMain {
            receiver.onReceive(
                service,
                Intent("neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE")
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE", PACKAGE)
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN", token)
            )
        }

        postsFail = false
        runPostedChecks(blocker, visibleCallbacks)

        assertTrue(overlay.shown.isEmpty())
        assertEquals(
            "an expired wake must become a fresh relative recovery boundary",
            wallClockMs + 1_500L + 20_000L,
            fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        )

        onMain { fakeScheduler.advanceTimeBy(19_999L) }
        runPostedChecks(blocker, visibleCallbacks)
        assertTrue("the refreshed boundary must not run early", overlay.shown.isEmpty())
        onMain { fakeScheduler.advanceTimeBy(1L) }
        runPostedChecks(blocker, visibleCallbacks)

        assertEquals(
            "the refreshed boundary must cover the denied app",
            listOf(PACKAGE),
            overlay.shown.toList()
        )
        destroyOnMain(blocker)
    }

    @Test
    fun productionWakeAlarmReceiverRecomputesFromCurrentWallClock() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val wakeQueue = ArrayDeque<Runnable>()
        // One second before the deny window opens, so the decision depends on the clock it reads.
        var wallClockMs = TEN_AM_MS - 1_000L
        var elapsedRealtimeMs = 5_000L
        val shows = CopyOnWriteArrayList<String>()
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { wallClockMs }
            elapsedRealtimeMsProvider = { elapsedRealtimeMs }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                wakeQueue.addLast(runnable)
                true
            }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker, onShow = { shows += it })
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        check(coordinator.accept(snapshotDenyingAllFromTenToOneMinutePast()))

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        val token = scheduledAlarmToken(blocker)

        wallClockMs += 2_000L
        elapsedRealtimeMs += 2_000L
        val receiver = getField(blocker, "schedulerWakeReceiver") as android.content.BroadcastReceiver
        onMain {
            receiver.onReceive(
                service,
                Intent("neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE")
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE", PACKAGE)
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN", token)
            )
        }

        awaitQuiescent(blocker)
        assertTrue(
            "alarm onReceive must not decide synchronously",
            overlay.shown.isEmpty()
        )

        runPostedChecks(blocker, wakeQueue)

        assertEquals(
            "one alarm must produce one cover, decided at the current wall clock",
            listOf(PACKAGE),
            shows.toList()
        )
        destroyOnMain(blocker)
    }

    @Test
    fun productionRecoveryWakeAlarmReceiverAcceptsOnlyCurrentTokenAndWakesOnce() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val wakeQueue = ArrayDeque<Runnable>()
        var wallClockMs = 1_000_000L
        var elapsedRealtimeMs = 5_000L
        val shows = CopyOnWriteArrayList<String>()
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { wallClockMs }
            elapsedRealtimeMsProvider = { elapsedRealtimeMs }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                wakeQueue.addLast(runnable)
                true
            }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker, onShow = { shows += it })
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        // Replace the keyed wake so the first token becomes stale and only the second may wake.
        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        val firstToken = scheduledAlarmToken(blocker)
        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        val secondToken = scheduledAlarmToken(blocker)
        assertTrue("replacement must receive a distinct alarm token", firstToken != secondToken)
        val receiver = getField(blocker, "schedulerWakeReceiver") as android.content.BroadcastReceiver
        fun deliver(token: Long) {
            onMain {
                receiver.onReceive(
                    service,
                    Intent("neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE")
                        .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE", PACKAGE)
                        .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN", token)
                )
            }
        }

        deliver(firstToken)
        runPostedChecks(blocker, wakeQueue)
        assertTrue("a replaced recovery token must be rejected", overlay.shown.isEmpty())

        wallClockMs += 1_000L
        elapsedRealtimeMs += 1_000L
        deliver(secondToken)
        deliver(secondToken)
        runPostedChecks(blocker, wakeQueue)
        deliver(secondToken)
        runPostedChecks(blocker, wakeQueue)

        assertEquals("the current recovery token must act exactly once", listOf(PACKAGE), shows.toList())
        destroyOnMain(blocker)
    }

    @Test
    fun removingPlanCancelsPendingProductionRecoveryWake() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val wakeQueue = ArrayDeque<Runnable>()
        var wallClockMs = 1_000_000L
        var elapsedRealtimeMs = 5_000L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { wallClockMs }
            elapsedRealtimeMsProvider = { elapsedRealtimeMs }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                wakeQueue.addLast(runnable)
                true
            }
        }
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "setupReady", true)

        onMain {
            invokePrivate(
                blocker,
                "applyRecheckPlan",
                RecheckPlanUpdate(
                    sourceOrderIdentity = SourceOrderIdentity(1L),
                    lifecycleGeneration = LifecycleGeneration(1L),
                    acceptedRuntimeRevision = RuntimeRevision(0L),
                    packageName = PACKAGE,
                    plan = AppRuleRecheckPlan(
                        delayMillis = 1_000L,
                        maxDelayMillis = 20_000L,
                        dueAtWallClockMs = wallClockMs + 1_000L
                    )
                )
            )
        }
        val recoveryToken = scheduledAlarmToken(blocker)
        assertTrue(
            "a plan must leave a registered wake",
            scheduledKeys(blocker).contains(PACKAGE)
        )

        onMain {
            invokePrivate(
                blocker,
                "applyRecheckPlan",
                RecheckPlanUpdate(
                    sourceOrderIdentity = SourceOrderIdentity(1L),
                    lifecycleGeneration = LifecycleGeneration(1L),
                    acceptedRuntimeRevision = RuntimeRevision(0L),
                    packageName = PACKAGE,
                    plan = null
                )
            )
        }

        val receiver = getField(blocker, "schedulerWakeReceiver") as android.content.BroadcastReceiver
        onMain {
            receiver.onReceive(
                service,
                Intent("neth.iecal.curbox.blockers.APP_RULE_SCHEDULER_WAKE")
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_PACKAGE", PACKAGE)
                    .putExtra("neth.iecal.curbox.blockers.EXTRA_SCHEDULER_TOKEN", recoveryToken)
            )
        }

        assertTrue(
            "removing a plan must invalidate its pending recovery alarm before wake delivery",
            wakeQueue.isEmpty()
        )
        assertTrue(
            "plan removal must remove the paired scheduled wake",
            scheduledKeys(blocker).isEmpty()
        )
        destroyOnMain(blocker)
    }

    @Test
    fun stalePlanCancellationCannotRemoveReplacementRegistration() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        var wallClockMs = 1_000_000L
        var elapsedRealtimeMs = 5_000L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { wallClockMs }
            elapsedRealtimeMsProvider = { elapsedRealtimeMs }
        }
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "setupReady", true)
        val plan = AppRuleRecheckPlan(
            delayMillis = 1_000L,
            maxDelayMillis = 20_000L,
            dueAtWallClockMs = wallClockMs + 1_000L
        )
        fun applyPlan(sourceOrder: Long, nextPlan: AppRuleRecheckPlan?) {
            onMain {
                invokePrivate(
                    blocker,
                    "applyRecheckPlan",
                    RecheckPlanUpdate(
                        sourceOrderIdentity = SourceOrderIdentity(sourceOrder),
                        lifecycleGeneration = LifecycleGeneration(1L),
                        acceptedRuntimeRevision = RuntimeRevision(0L),
                        packageName = PACKAGE,
                        plan = nextPlan
                    )
                )
            }
        }

        applyPlan(1L, plan)
        val oldToken = scheduledAlarmToken(blocker)
        applyPlan(2L, plan)
        val replacementToken = scheduledAlarmToken(blocker)
        assertTrue("replacement must use a new registration token", oldToken != replacementToken)
        assertTrue("replacement must remain a scheduler registration", scheduledKeys(blocker).contains(PACKAGE))

        // This is the old worker update arriving after a newer plan has installed its recovery.
        applyPlan(1L, null)

        assertEquals(
            "a stale plan cancellation must not remove the replacement alarm",
            replacementToken,
            scheduledAlarmToken(blocker)
        )
        assertTrue(
            "a stale plan cancellation must retain the replacement scheduled wake",
            scheduledKeys(blocker).contains(PACKAGE)
        )

        applyPlan(2L, null)
        assertTrue(scheduledKeys(blocker).isEmpty())
        destroyOnMain(blocker)
    }

    @Test
    fun olderWakeCleanupRetainsNewerSameDueWakeForTheSamePackage() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val wallClockMs = 1_000_000L
        val elapsedRealtimeMs = 5_000L
        val dueAtWallClockMs = wallClockMs + 1_000L
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        val queued = ArrayDeque<Runnable>()
        var replacementToken = Long.MIN_VALUE
        var replacementDueAtWallClockMs = Long.MIN_VALUE
        // What the screen shows to the older wake's check, then to the newer one, then later.
        var screen = Screen.OTHER_APP
        lateinit var blocker: AppRuleBlocker
        blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                queued.addLast(runnable)
                true
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = {
                    if (replacementToken == Long.MIN_VALUE) {
                        invokePrivate(
                            blocker,
                            "scheduleRecheckAtWallClock",
                            PACKAGE,
                            dueAtWallClockMs
                        )
                        replacementToken = scheduledAlarmToken(blocker)
                        replacementDueAtWallClockMs =
                            fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
                                ?: error("the replacement alarm must remain scheduled before delivery")
                        blocker.onWakeFromScheduler(PACKAGE, replacementToken)
                    }
                    AppRuleBlocker.ActiveWindowSnapshot(
                        packageName = if (screen == Screen.TARGET_APP) PACKAGE else OTHER_PACKAGE
                    )
                },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(if (screen == Screen.TARGET_APP) PACKAGE else OTHER_PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = screen == Screen.OTHER_APP_AND_UNREADABLE_WINDOW,
                        applicationWindowCount =
                            if (screen == Screen.OTHER_APP_AND_UNREADABLE_WINDOW) 2 else 1
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        check(coordinator.accept(snapshotWithTargetAllowance()))

        onMain { invokePrivate(blocker, "scheduleRecheckAtWallClock", PACKAGE, dueAtWallClockMs) }
        val originalToken = scheduledAlarmToken(blocker)
        val originalDueAtWallClockMs = fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        assertTrue(onMain { fakeScheduler.triggerWake(PACKAGE) })
        assertEquals(1, queued.size)

        onMain { queued.removeFirst().run() }
        awaitQuiescent(blocker)

        assertTrue("the test must publish a replacement alarm", replacementToken != originalToken)
        assertEquals(
            "the replacement has the same deadline as the consumed wake",
            originalDueAtWallClockMs,
            replacementDueAtWallClockMs
        )

        // The newer wake's check cannot read every window. It must still know that PACKAGE is
        // waiting, so it keeps a boundary for it. The older check's cleanup must not drop that.
        screen = Screen.OTHER_APP_AND_UNREADABLE_WINDOW
        runPostedChecks(blocker, queued)
        assertFalse("the target app is not on screen yet", overlay.isCovered(PACKAGE))
        assertEquals(
            "the newer wake's package must get a recovery boundary",
            wallClockMs + 20_000L,
            fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        )

        screen = Screen.TARGET_APP
        onMain { fakeScheduler.advanceTimeBy(20_000L) }
        runPostedChecks(blocker, queued)
        assertTrue(
            "the retained wake must end in a cover once the denied app can be seen",
            overlay.isCovered(PACKAGE)
        )
        destroyOnMain(blocker)
    }

    @Test
    fun notVisiblePackageIsNotRearmedForAnotherUnknownApplicationSlot() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = 1_000_000L,
            initialElapsedRealtimeMs = 5_000L
        )
        val queued = ArrayDeque<Runnable>()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                queued.addLast(runnable)
                true
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = OTHER_PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = emptySet(),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = true,
                        applicationWindowCount = 1
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        setField(blocker, "currentForegroundPackage", PACKAGE)
        val evidenceModule = getField(blocker, "foregroundEvidenceModule")!!
        evidenceModule.javaClass.getDeclaredField("lastRealSignal").apply {
            isAccessible = true
            set(
                evidenceModule,
                SignalFact(
                    kind = ObservationKind.REAL_EVENT,
                    eventPackage = PACKAGE,
                    eventWallMs = fakeScheduler.currentWallClockMs,
                    eventElapsedMs = fakeScheduler.currentElapsedRealtimeMs
                )
            )
        }

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
        assertTrue(onMain { fakeScheduler.triggerWake(PACKAGE) })
        repeat(4) { onMain { queued.removeFirst().run() } }

        assertFalse(
            "NotVisible evidence for the pending package must cancel its wake even when another window slot is unknown",
            fakeScheduler.hasScheduled(PACKAGE)
        )
        destroyOnMain(blocker)
    }

    /**
     * A wake fires and its check waits on main. Before the check runs, a newer plan is registered
     * for the visible package and for another package that still has an unknown window slot. The
     * check and its retries must leave both registrations alone. The worker's plan posts are held,
     * so the registrations are read before they arrive. Then the posts run in the order the worker
     * made them, and the visible package's registration must become the worker's plan while the
     * other package keeps its plan. The last step shows the held posts were real.
     */
    @Test
    fun anUnknownWindowSlotDoesNotReplaceANewerPlanForTheVisibleOrAnotherPackage() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = 1_000_000L,
            initialElapsedRealtimeMs = 5_000L
        )
        val queued = ArrayDeque<Runnable>()
        val ownerPost = HoldingOwnerPost()
        val workerPlans = CopyOnWriteArrayList<RecheckPlanUpdate>()
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler, ownerPost = ownerPost).apply {
            wallClockMsProvider = { fakeScheduler.currentWallClockMs }
            elapsedRealtimeMsProvider = { fakeScheduler.currentElapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            // Runs on the worker right before each of its posts, so every post of the worker is
            // held and none can run before the test says.
            decisionOutcomeSinkObserver = { outcome ->
                if (outcome is DecisionOutcome.RecheckPlanReady) workerPlans += outcome.update
                ownerPost.holdNextPostOf(Thread.currentThread())
            }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                queued.addLast(runnable)
                true
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = emptySet(),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = true,
                        applicationWindowCount = 1
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))
        setField(blocker, "currentForegroundPackage", PACKAGE)
        // One minute of allowance and no usage yet, so the worker's boundary is one minute away.
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        check(coordinator.accept(snapshotWithSpentTargetAllowance()))
        val evidenceModule = getField(blocker, "foregroundEvidenceModule")!!
        evidenceModule.javaClass.getDeclaredField("lastRealSignal").apply {
            isAccessible = true
            set(
                evidenceModule,
                SignalFact(
                    kind = ObservationKind.REAL_EVENT,
                    eventPackage = PACKAGE,
                    eventWallMs = fakeScheduler.currentWallClockMs,
                    eventElapsedMs = fakeScheduler.currentElapsedRealtimeMs
                )
            )
        }

        try {
            onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
            onMain { invokePrivate(blocker, "scheduleRecheck", OTHER_PACKAGE, 1_000L, 20_000L, 0L) }
            assertTrue(onMain { fakeScheduler.triggerWake(PACKAGE) })
            assertTrue(onMain { fakeScheduler.triggerWake(OTHER_PACKAGE) })
            assertTrue("a wake must queue its visible check", queued.isNotEmpty())

            val newPlanDueMs = fakeScheduler.currentWallClockMs + 7_000L
            val otherNewPlanDueMs = fakeScheduler.currentWallClockMs + 9_000L
            onMain {
                invokePrivate(blocker, "scheduleRecheckAtWallClock", PACKAGE, newPlanDueMs)
                invokePrivate(blocker, "scheduleRecheckAtWallClock", OTHER_PACKAGE, otherNewPlanDueMs)
            }
            val newToken = scheduledAlarmToken(blocker)
            val otherNewToken = scheduledAlarmToken(blocker, OTHER_PACKAGE)

            // The first check and the retries it posts, all on main, as the looper runs them.
            var runs = 0
            while (queued.isNotEmpty() && runs < MAX_CHECK_RUNS) {
                onMain { queued.removeFirst().run() }
                runs++
            }
            check(queued.isEmpty()) { "the checks did not stop retrying after $runs runs" }
            awaitQuiescent(blocker)

            assertTrue("the visible package must reach the worker plan", workerPlans.any { it.packageName == PACKAGE })
            assertEquals(
                "a Visible result must not let an unrelated unknown window overwrite the new plan",
                newToken,
                scheduledAlarmToken(blocker)
            )
            assertEquals(newPlanDueMs, fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs)
            assertEquals(
                "fallback recovery must not replace a plan registered before the check",
                otherNewToken,
                scheduledAlarmToken(blocker, OTHER_PACKAGE)
            )
            assertEquals(otherNewPlanDueMs, fakeScheduler.getScheduled(OTHER_PACKAGE)?.dueAtWallClockMs)

            ownerPost.drainHeld().forEach { held -> onMain { held.run() } }
            awaitQuiescent(blocker)

            val scheduled = checkNotNull(fakeScheduler.getScheduled(PACKAGE))
            assertTrue("the worker must replace the earlier target registration", scheduled.token != newToken)
            assertEquals(
                "the worker registration must end when the unused minute does",
                fakeScheduler.currentWallClockMs + 60_000L,
                scheduled.dueAtWallClockMs
            )
            assertEquals(
                "the worker plan for the visible package must not touch the other package",
                otherNewToken,
                scheduledAlarmToken(blocker, OTHER_PACKAGE)
            )
        } finally {
            destroyOnMain(blocker)
        }
    }

    @Test
    fun staleNotVisibleCancellationCannotRemoveReplacementRegistration() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        var wallClockMs = 1_000_000L
        var elapsedRealtimeMs = 5_000L
        var useReplacementObservation = false
        var replacementToken = Long.MIN_VALUE
        lateinit var blocker: AppRuleBlocker
        val fakeScheduler = FakeWakeScheduler(
            initialWallClockMs = wallClockMs,
            initialElapsedRealtimeMs = elapsedRealtimeMs
        )
        blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { wallClockMs }
            elapsedRealtimeMsProvider = { elapsedRealtimeMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = {
                    if (useReplacementObservation) {
                        if (replacementToken == Long.MIN_VALUE) {
                            invokePrivate(blocker, "scheduleRecheck", PACKAGE, 60_000L, 60_000L, 0L)
                            replacementToken = scheduledAlarmToken(blocker)
                        }
                        AppRuleBlocker.ActiveWindowSnapshot(packageName = OTHER_PACKAGE)
                    } else {
                        AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE)
                    }
                },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = emptySet(),
                        hasApplicationWindow = false,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE, OTHER_PACKAGE))

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 60_000L, 60_000L, 0L) }
        val oldToken = scheduledAlarmToken(blocker)
        val evidenceModule = getField(blocker, "foregroundEvidenceModule")!!
        evidenceModule.javaClass.getDeclaredField("lastRealSignal").apply {
            isAccessible = true
            set(
                evidenceModule,
                SignalFact(
                    kind = ObservationKind.REAL_EVENT,
                    eventPackage = PACKAGE,
                    eventWallMs = wallClockMs,
                    eventElapsedMs = elapsedRealtimeMs
                )
            )
        }

        useReplacementObservation = true
        onMain {
            invokePrivate(
                blocker,
                "checkCurrentlyVisibleApplications",
                ObservationKind.REAL_EVENT,
                0
            )
        }

        assertTrue("the observation must install a replacement registration", replacementToken != oldToken)
        assertTrue(
            "the replacement wake must still be registered: ${scheduledKeys(blocker)}",
            scheduledKeys(blocker).contains(PACKAGE)
        )
        assertEquals(
            "a stale NotVisible cancellation must not remove the replacement alarm",
            replacementToken,
            scheduledAlarmToken(blocker)
        )
        destroyOnMain(blocker)
    }

    @Test
    fun relativeVisibilityAndSuspendedRecoveryRefreshesExpiredBoundary() {
        listOf(false, true).forEach { suspended ->
            val service = RecordingService().also { it.attach(InstrumentationContext.context) }
            val queued = ArrayDeque<Runnable>()
            val delays = mutableListOf<Long>()
            var wallClockMs = 1_000_000L
            var elapsedRealtimeMs = 5_000L
            val fakeScheduler = FakeWakeScheduler(
                initialWallClockMs = wallClockMs,
                initialElapsedRealtimeMs = elapsedRealtimeMs
            )
            val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
                wallClockMsProvider = { wallClockMs }
                elapsedRealtimeMsProvider = { elapsedRealtimeMs }
                screenInteractiveProvider = { true }
                keyguardLockedProvider = { false }
                visibleApplicationCheckPostDelayed = { runnable, delayMillis ->
                    delays += delayMillis
                    queued.addLast(runnable)
                    true
                }
            }
            installObservation(
                blocker,
                scriptedObservation(
                    active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
                    windows = {
                        AppRuleBlocker.ApplicationWindowSnapshot(
                            packages = emptySet(),
                            hasApplicationWindow = true,
                            hasUnknownApplicationWindow = true,
                            applicationWindowCount = 1
                        )
                    }
                )
            )
            val repository = EmptySessionRepository()
            setField(blocker, "service", service)
            installRecordingBlockOverlay(blocker)
            setField(blocker, "sessionRepository", repository)
            setField(blocker, "enforcement", AppRuleEnforcement(repository))
            setField(blocker, "setupReady", true)
            setField(blocker, "launchablePackages", setOf(PACKAGE))
            setField(blocker, "foregroundEvidenceSuspended", suspended)
            if (suspended) setField(blocker, "suspendedForegroundPackage", PACKAGE)

            onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 1_000L, 20_000L, 0L) }
            assertTrue(fakeScheduler.hasScheduled(PACKAGE))
            wallClockMs += 1_000L
            elapsedRealtimeMs += 1_000L
            fakeScheduler.currentWallClockMs = wallClockMs
            fakeScheduler.currentElapsedRealtimeMs = elapsedRealtimeMs
            assertTrue(
                "the due package wake must enqueue a visible observation",
                onMain { fakeScheduler.triggerWake(PACKAGE) }
            )
            // With no package identity, another immediate read cannot add evidence. The keyed
            // wall-clock wake preserves the expired boundary for the next useful observation.
            val recoveryAttempts = 1
            repeat(recoveryAttempts) { attempt ->
                onMain { queued.removeFirst().run() }
                if (attempt < recoveryAttempts - 1 && queued.isNotEmpty()) {
                    val nextDelay = delays.last()
                    wallClockMs += nextDelay
                    elapsedRealtimeMs += nextDelay
                    fakeScheduler.currentWallClockMs = wallClockMs
                    fakeScheduler.currentElapsedRealtimeMs = elapsedRealtimeMs
                }
            }

            val scheduled = fakeScheduler.getScheduled(PACKAGE)
                ?: error("relative recovery must retain a scheduled package")
            assertEquals(
                "${if (suspended) "suspended" else "unknown"} recovery must use a fresh relative boundary",
                wallClockMs + 20_000L,
                scheduled.dueAtWallClockMs
            )
            assertEquals(listOf(0L), delays)
            destroyOnMain(blocker)
        }
    }

    @Test
    fun visibleReconciliationPostFailureRecoversWithTheSameGeneration() {
        listOf(false, true).forEach { throws ->
            val service = RecordingService().also { it.attach(InstrumentationContext.context) }
            service.lastBackPressTimeStamp = 0L
            val queued = ArrayDeque<Runnable>()
            var failNextPost = true
            val blocker = AppRuleBlocker().apply {
                screenInteractiveProvider = { true }
                keyguardLockedProvider = { false }
                visibleApplicationCheckPostDelayed = { runnable, _ ->
                    if (failNextPost) {
                        failNextPost = false
                        if (throws) error("visible reconciliation post failed") else false
                    } else {
                        queued.addLast(runnable)
                        true
                    }
                }
            }
            installObservation(
                blocker,
                scriptedObservation(
                    active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                    windows = {
                        AppRuleBlocker.ApplicationWindowSnapshot(
                            packages = setOf(PACKAGE),
                            hasApplicationWindow = true,
                            hasUnknownApplicationWindow = false
                        )
                    }
                )
            )
            val repository = EmptySessionRepository()
            setField(blocker, "service", service)
            val overlay = installRecordingBlockOverlay(blocker)
            setField(blocker, "sessionRepository", repository)
            setField(blocker, "enforcement", AppRuleEnforcement(repository))
            setField(blocker, "setupReady", true)
            setField(blocker, "launchablePackages", setOf(PACKAGE))
            val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
            coordinator.accept(snapshotWithGlobalDeny())

            onMain {
                invokePrivate(
                    blocker,
                    "postVisibleApplicationCheck",
                    0L,
                    0L
                )
            }
            runPostedChecks(blocker, queued)

            assertTrue(
                "recovery after a failed post (throws=$throws) must cover the denied app",
                overlay.isCovered(PACKAGE)
            )
            destroyOnMain(blocker)
        }
    }

    @Test
    fun visibleReconciliationCallbackIsIgnoredAfterItsGenerationChanges() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val queued = ArrayDeque<Runnable>()
        val blocker = AppRuleBlocker().apply {
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            visibleApplicationCheckPostDelayed = { runnable, _ ->
                queued.addLast(runnable)
                true
            }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        val overlay = installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        coordinator.accept(snapshotWithGlobalDeny())

        onMain {
            invokePrivate(
                blocker,
                "postVisibleApplicationCheck",
                0L,
                0L
            )
        }
        (getField(blocker, "recheckGeneration") as java.util.concurrent.atomic.AtomicLong)
            .incrementAndGet()
        runPostedChecks(blocker, queued)

        assertTrue(
            "a stale visible reconciliation callback must not cover after generation change",
            overlay.shown.isEmpty()
        )

        onMain {
            invokePrivate(
                blocker,
                "postVisibleApplicationCheck",
                0L,
                0L
            )
        }
        runPostedChecks(blocker, queued)
        assertTrue("a current callback covers the same app", overlay.isCovered(PACKAGE))
        destroyOnMain(blocker)
    }

    @Test
    fun unrelatedSettingsEmissionKeepsExistingBoundaryJob() {
        val service = RecordingService().also { it.attach(InstrumentationContext.context) }
        val nowMs = 1_000_000L
        val fakeScheduler = FakeWakeScheduler(initialWallClockMs = nowMs)
        val blocker = AppRuleBlocker(wakeScheduler = fakeScheduler).apply {
            wallClockMsProvider = { nowMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        installObservation(
            blocker,
            scriptedObservation(
                active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
                windows = {
                    AppRuleBlocker.ApplicationWindowSnapshot(
                        packages = setOf(PACKAGE),
                        hasApplicationWindow = true,
                        hasUnknownApplicationWindow = false
                    )
                }
            )
        )
        fun allowingMinutes(minutes: Long) = snapshotWithTargetAllowance().let { snapshot ->
            snapshot.copy(appRules = snapshot.appRules.map { it.copy(allowedMinutes = minutes) })
        }
        val snapshot = allowingMinutes(5L)
        val repository = EmptySessionRepository()
        setField(blocker, "service", service)
        installRecordingBlockOverlay(blocker)
        setField(blocker, "sessionRepository", repository)
        setField(blocker, "enforcement", AppRuleEnforcement(repository))
        setField(blocker, "setupReady", true)
        setField(blocker, "launchablePackages", setOf(PACKAGE))
        val coordinator = getField(blocker, "snapshot") as AppRuleSnapshotCoordinator
        check(coordinator.accept(snapshot))
        fun emit(rules: AppRuleSnapshot) = onMain {
            invokePrivate(
                blocker,
                "applySettingsSnapshot",
                Settings(appRuleSnapshot = rules, isReelCounterOn = false)
            )
        }

        onMain { invokePrivate(blocker, "scheduleRecheck", PACKAGE, 10_000L, 20_000L, 0L) }
        val tokenBefore = scheduledAlarmToken(blocker)
        emit(snapshot)

        assertEquals(
            "an unrelated emission must leave the alarm alone",
            tokenBefore,
            scheduledAlarmToken(blocker)
        )
        assertEquals(nowMs + 10_000L, fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs)

        // The same emission with a changed rule drops the old boundary, and the next look at the
        // screen sets the one the new rule asks for.
        emit(allowingMinutes(10L))
        assertFalse(fakeScheduler.hasScheduled(PACKAGE))
        onMain { invokePrivate(blocker, "checkCurrentlyVisibleApplications") }
        awaitQuiescent(blocker)
        assertEquals(
            "ten unused minutes end ten minutes from now",
            nowMs + 600_000L,
            fakeScheduler.getScheduled(PACKAGE)?.dueAtWallClockMs
        )
        destroyOnMain(blocker)
    }

    private class ConnectedBlocker(
        val blocker: AppRuleBlocker,
        val service: RecordingService,
        val overlay: RecordingBlockOverlayWindows,
        /** Screens the blocker asked the system to open. */
        val openedScreens: List<Intent>,
        private val guardianReceiver: android.content.BroadcastReceiver
    ) {
        /** The id of this connection, as the service tells it to a guardian screen. */
        lateinit var connectionId: String

        fun send(intent: Intent) = onMain { guardianReceiver.onReceive(service, intent) }
    }

    /**
     * Runs [check] against a blocker that went through the real setup with fake ports: [PACKAGE]
     * is in front and [settings] is what is stored. The blocker is destroyed afterwards.
     */
    /** A connected blocker whose stored rules deny [PACKAGE], for guardian screen signals. */
    private fun withGuardianScreens(check: (ConnectedBlocker) -> Unit) = withConnectedBlocker(
        System.currentTimeMillis(),
        Settings(appRuleSnapshot = snapshotWithGlobalDeny().normalized()),
        check
    )

    private fun ConnectedBlocker.reportOpened(
        requestId: String,
        process: FakeScreenProcess?,
        previousRequestId: String? = null
    ) = send(
        guardianLifecycleIntent(
            GuardianApprovalActivity.INTENT_ACTION_OPENED,
            PACKAGE,
            requestId,
            connectionId,
            previousRequestId,
            process
        )
    )

    private fun ConnectedBlocker.die(process: FakeScreenProcess) {
        process.die()
        awaitQuiescent(blocker)
    }

    private fun withConnectedBlocker(
        nowMs: Long,
        settings: Settings,
        check: (ConnectedBlocker) -> Unit
    ) {
        val service = RecordingService().also {
            it.attach(InstrumentationContext.context)
            it.lastBackPressTimeStamp = 0L
        }
        val overlay = RecordingBlockOverlayWindows()
        val openedScreens = CopyOnWriteArrayList<Intent>()
        val observation = scriptedObservation(
            active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = PACKAGE) },
            windows = {
                AppRuleBlocker.ApplicationWindowSnapshot(
                    packages = setOf(PACKAGE),
                    hasApplicationWindow = true,
                    hasUnknownApplicationWindow = false
                )
            }
        )
        val blocker = AppRuleBlocker(
            depsFactory = { host, depsContext ->
                DefaultAppRuleDepsFactory.create(host, depsContext).copy(
                    settingsInput = StoredSettingsInput(settings),
                    sessionRepository = EmptySessionRepository(),
                    packageScopeReader = AppRulePackageScopeReader(
                        launchableReader = { setOf(PACKAGE) },
                        essentialReader = { emptySet() }
                    ),
                    foregroundObservationSource = observation.source,
                    effects = object : AppRuleEffects {
                        override fun pressHome() = Unit
                        override fun startActivity(intent: Intent) {
                            openedScreens += intent
                        }
                    },
                    newWakeScheduler = { FakeWakeScheduler() },
                    newBlockOverlayWindows = { _, _, _ -> overlay }
                )
            }
        ).apply {
            wallClockMsProvider = { nowMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
        }
        try {
            onMain { blocker.setup(service) }
            awaitReady(blocker)
            onMain { blocker.setupReceivers() }
            val guardianReceiver = service.registeredReceivers.first { (_, filter) ->
                filter.hasAction(GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED)
            }.first
            val connected = ConnectedBlocker(blocker, service, overlay, openedScreens, guardianReceiver)
            // Registering the receivers asks an open guardian screen to report itself. That
            // request names the connection a screen has to answer to.
            connected.connectionId = checkNotNull(
                service.sentBroadcasts.single {
                    it.action == GuardianApprovalActivity.INTENT_ACTION_STATE_REQUEST
                }.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
            )
            sendWindowEventOnMain(blocker, PACKAGE)
            awaitQuiescent(blocker)
            check(connected)
        } finally {
            destroyOnMain(blocker)
        }
    }

    private fun snapshotWithGlobalDeny(): AppRuleSnapshot {
        val target = AppRuleAppGroup("target", "Target", listOf(PACKAGE))
        return AppRuleSnapshot(
            appGroups = listOf(target),
            appRules = listOf(
                AppRule(
                    id = "global",
                    name = "Global lockdown",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope(includeAllApps = true),
                    allowedMinutes = 0
                )
            )
        )
    }

    /** Denies every app from 10:00 to 10:01 on [TEN_AM_MS]'s day and allows it outside that. */
    private fun snapshotDenyingAllFromTenToOneMinutePast(): AppRuleSnapshot =
        snapshotWithGlobalDeny().let { snapshot ->
            snapshot.copy(
                appRules = snapshot.appRules.map {
                    it.copy(timeRanges = listOf(AppRuleTimeRange(10 * 60, 10 * 60 + 1)))
                }
            )
        }

    private fun snapshotWithTargetAllowance(): AppRuleSnapshot {
        val target = AppRuleAppGroup("target", "Target", listOf(PACKAGE))
        return AppRuleSnapshot(
            appGroups = listOf(target),
            appRules = listOf(
                AppRule(
                    id = "target",
                    name = "Target allowance",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(target.id),
                    allowedMinutes = 0
                )
            )
        )
    }

    private fun snapshotWithTargetAndGlobalDeny(): AppRuleSnapshot {
        val target = AppRuleAppGroup("target", "Target", listOf(PACKAGE))
        return AppRuleSnapshot(
            appGroups = listOf(target),
            appRules = listOf(
                AppRule(
                    id = "target",
                    name = "Target allowance",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(target.id),
                    allowedMinutes = 1
                ),
                AppRule(
                    id = "global",
                    name = "Global lockdown",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope(includeAllApps = true),
                    allowedMinutes = 0
                )
            )
        )
    }

    private fun snapshotWithSpentTargetAllowance(): AppRuleSnapshot {
        val target = AppRuleAppGroup("target", "Target", listOf(PACKAGE))
        return AppRuleSnapshot(
            appGroups = listOf(target),
            appRules = listOf(
                AppRule(
                    id = "target",
                    name = "Target allowance",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(target.id),
                    allowedMinutes = 1
                )
            )
        )
    }

    private fun snapshotWithSplitAllowances(): AppRuleSnapshot {
        val target = AppRuleAppGroup("target", "Target", listOf(PACKAGE))
        val other = AppRuleAppGroup("other", "Other", listOf(OTHER_PACKAGE))
        return AppRuleSnapshot(
            appGroups = listOf(target, other),
            appRules = listOf(
                AppRule(
                    id = "target",
                    name = "Target allowance",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(target.id),
                    allowedMinutes = 1
                ),
                AppRule(
                    id = "other",
                    name = "Other allowance",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(other.id),
                    allowedMinutes = 1
                )
            )
        )
    }

    private class EmptySessionRepository(
        private val sessions: List<ForegroundSession> = emptyList()
    ) : CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) = 1L
        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = sessions

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = sessionsForUseDay(useDayId).sinceGeneration(generationStartedAtMs)
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    /**
     * Reports one session of [packageName] that began at [startedAtMs] and ends at [nowMs], so
     * usage grows as a virtual clock moves. Sessions the blocker starts are ignored, which keeps
     * the usage from being counted twice.
     */
    private class ForegroundSinceRepository(
        private val useDayId: String,
        private val packageName: String,
        private val startedAtMs: Long,
        private val nowMs: () -> Long
    ) : CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) = 1L
        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> =
            listOf(
                ForegroundSession(
                    useDayId = this.useDayId,
                    packageName = packageName,
                    startedAtMs = startedAtMs,
                    endedAtMs = nowMs()
                )
            )

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = sessionsForUseDay(useDayId).sinceGeneration(generationStartedAtMs)
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    private class SessionRecordingRepository : CurrentUseDaySessionRepository {
        private var nextId = 0L
        private val packagesById = mutableMapOf<Long, String>()
        val startedPackages = java.util.Collections.synchronizedList(mutableListOf<String>())
        val finishedPackages = java.util.Collections.synchronizedList(mutableListOf<String>())

        override suspend fun startSession(
            useDayId: String,
            packageName: String,
            startedAtMs: Long
        ): Long = synchronized(this) {
            val id = ++nextId
            packagesById[id] = packageName
            startedPackages += packageName
            id
        }

        override suspend fun finishSession(id: Long, endedAtMs: Long) {
            synchronized(this) {
                packagesById[id]?.let(finishedPackages::add)
            }
        }

        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = emptyList()

        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = emptyList()
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    private fun scheduledKeys(blocker: AppRuleBlocker): Set<String> {
        val scheduler = blocker.wakeScheduler as? FakeWakeScheduler ?: return emptySet()
        return scheduler.scheduledKeys()
    }

    private fun scheduledAlarmToken(
        blocker: AppRuleBlocker,
        packageName: String = PACKAGE
    ): Long {
        val scheduler = checkNotNull(blocker.wakeScheduler as? FakeWakeScheduler) {
            "FakeWakeScheduler is required on blocker"
        }
        val entry = scheduler.getScheduled(packageName)
            ?: error("scheduled alarm registration is missing for $packageName")
        return entry.token
    }

    /** Runs the posted screen checks in order, with the ones they post, until none are left. */
    private fun runPostedChecks(blocker: AppRuleBlocker, queued: ArrayDeque<Runnable>) {
        awaitQuiescent(blocker)
        var runs = 0
        while (queued.isNotEmpty()) {
            check(runs++ < MAX_CHECK_RUNS) { "the screen checks did not stop" }
            onMain { queued.removeFirst().run() }
            awaitQuiescent(blocker)
        }
    }

    /** Delivers a window state event the way the framework does: on main. */
    private fun sendWindowEventOnMain(blocker: AppRuleBlocker, packageName: String = PACKAGE) {
        val event = AccessibilityFrameworkTestObjects.createEvent(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        )
        try {
            event.packageName = packageName
            onMain { blocker.doAppRuleCheck(event) }
        } finally {
            AccessibilityFrameworkTestObjects.releaseEvent(event)
        }
    }

    private fun destroyOnMain(blocker: AppRuleBlocker) {
        onMain { blocker.onDestroy() }
    }

    /**
     * Feeds [active] and [windows] to a blocker through the production observation source, which
     * replaces the window snapshot providers. [interactive] and [keyguardLocked] script the display
     * state the way the blocker's own providers do, so pass the same lambdas to both.
     */
    private fun scriptedObservation(
        active: () -> AppRuleBlocker.ActiveWindowSnapshot,
        windows: () -> AppRuleBlocker.ApplicationWindowSnapshot,
        interactive: () -> Boolean = { true },
        keyguardLocked: () -> Boolean = { false }
    ) = SnapshotForegroundObservation(
        activeWindow = active,
        applicationWindows = windows,
        displayState = {
            // Short circuits like the blocker's own display read: a dark screen never asks the keyguard.
            when {
                !interactive() -> DisplayState.SCREEN_OFF
                keyguardLocked() -> DisplayState.KEYGUARD
                else -> DisplayState.UNLOCKED
            }
        }
    )

    /**
     * What the legacy read saw when a test scripted no windows: [RecordingService] has no active
     * root and no window list, so the blocker got an empty, unknown application window list.
     */
    private fun emptyWindowObservation(
        interactive: () -> Boolean,
        keyguardLocked: () -> Boolean
    ) = scriptedObservation(
        active = { AppRuleBlocker.ActiveWindowSnapshot(packageName = null) },
        windows = {
            AppRuleBlocker.ApplicationWindowSnapshot(
                packages = emptySet(),
                hasApplicationWindow = false,
                hasUnknownApplicationWindow = true
            )
        },
        interactive = interactive,
        keyguardLocked = keyguardLocked
    )

    /** The device's own display state, for a blocker that sets no screen providers. */
    private fun deviceInteractive(): Boolean =
        (InstrumentationContext.context.getSystemService(android.content.Context.POWER_SERVICE)
            as android.os.PowerManager).isInteractive

    private fun deviceKeyguardLocked(): Boolean =
        (InstrumentationContext.context.getSystemService(android.content.Context.KEYGUARD_SERVICE)
            as android.app.KeyguardManager).isKeyguardLocked

    /** A blocker that never runs `setup` has no deps, so its fixture sets the source once. */
    private fun installObservation(blocker: AppRuleBlocker, observation: SnapshotForegroundObservation) {
        setField(blocker, "foregroundObservationSource", observation.source)
    }

    private fun awaitCondition(condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            SystemClock.sleep(10L)
        }
        return condition()
    }

    private enum class Screen { OTHER_APP, OTHER_APP_AND_UNREADABLE_WINDOW, TARGET_APP }

    private companion object {
        const val MAX_CHECK_RUNS = 10
        // Longer than this and the user sees the denied app stay open.
        const val MAX_NOTICEABLE_DELAY_MS = 1_000L
        const val PACKAGE = "com.example.reader"
        const val OTHER_PACKAGE = "com.example.other"
        const val TEST_GUARDIAN_CONNECTION_ID = "guardian-test-connection"
        val TEN_AM_MS = ZonedDateTime.of(2026, 9, 7, 10, 0, 0, 0, ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    }
}
