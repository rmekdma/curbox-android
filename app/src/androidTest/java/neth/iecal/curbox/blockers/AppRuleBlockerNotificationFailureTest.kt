package neth.iecal.curbox.blockers

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AppRuleEffects
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.CurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.DeterministicForegroundObservationSource
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.FakeWakeScheduler
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.LiveRuleNotificationModel
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.services.BaseBlockingService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A live notification that the framework did not take must not be remembered as posted. The next
 * refresh with the same content posts it again. Two failures are covered, because they leave the
 * service by different paths: no notification manager at all (a null return) and a manager that
 * throws. Once a post succeeds, the same content is not posted again.
 *
 * It reads what the framework sees (how often the service asked for the notification manager) and
 * what the blocker reports as published. A post attempt asks for the manager exactly once.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleBlockerNotificationFailureTest {
    @Test
    fun modelThatFoundNoNotificationManagerIsPostedAgainOnNextRefresh() =
        assertFailedPostIsRetried(ManagerMode.MISSING)

    @Test
    fun modelWhoseNotifyThrewIsPostedAgainOnNextRefresh() =
        assertFailedPostIsRetried(ManagerMode.THROWS)

    @Test
    fun sameModelPostedTwiceSuccessfullyNotifiesOnce() {
        Fixture(ManagerMode.WORKS).use { fixture ->
            fixture.setupAndSettle()
            assertEquals("the first refresh posts once", 1, fixture.service.attempts.get())
            assertEquals(1, fixture.publications.size)

            fixture.refreshExpectingNoPost()

            assertEquals("unchanged content must not notify again", 1, fixture.service.attempts.get())
            assertEquals(1, fixture.publications.size)
        }
    }

    private fun assertFailedPostIsRetried(failure: ManagerMode) {
        Fixture(failure).use { fixture ->
            fixture.setupAndSettle()
            val afterSetup = fixture.service.attempts.get()
            assertTrue("setup never tried to post", afterSetup >= 1)
            assertTrue("a failed post was reported as published", fixture.publications.isEmpty())

            fixture.refreshExpectingAttempts(afterSetup + 1)
            assertEquals("a failed post was not tried again", afterSetup + 1, fixture.service.attempts.get())
            assertTrue("a failed post was reported as published", fixture.publications.isEmpty())

            fixture.service.mode = ManagerMode.WORKS
            fixture.refreshExpectingAttempts(afterSetup + 2)
            assertEquals(afterSetup + 2, fixture.service.attempts.get())
            assertEquals("the recovered post was not published", 1, fixture.publications.size)

            fixture.refreshExpectingNoPost()
            assertEquals("a posted model was posted again", afterSetup + 2, fixture.service.attempts.get())
            assertEquals(1, fixture.publications.size)
        }
    }

    private enum class ManagerMode { WORKS, MISSING, THROWS }

    /** Counts post attempts and fails the way [mode] says. Everything else is the real service. */
    private class FlakyNotificationService(@Volatile var mode: ManagerMode) : BaseBlockingService() {
        val attempts = AtomicInteger(0)

        fun attach(context: Context) {
            attachBaseContext(context)
        }

        override fun getSystemService(name: String): Any? {
            if (name != Context.NOTIFICATION_SERVICE) return super.getSystemService(name)
            attempts.incrementAndGet()
            return when (mode) {
                ManagerMode.WORKS -> super.getSystemService(name)
                ManagerMode.MISSING -> null
                ManagerMode.THROWS -> throw IllegalStateException("notification manager is broken")
            }
        }
    }

    private class NoEffects : AppRuleEffects {
        override fun pressHome() = Unit
        override fun startActivity(intent: Intent) = Unit
    }

    /** One spent session of [DENIED], so the rule has fixed content that never changes. */
    private class SpentSessions(now: Long) : CurrentUseDaySessionRepository {
        val reads = AtomicInteger(0)

        private val sessions = listOf(
            ForegroundSession(
                id = 1L,
                useDayId = "",
                packageName = DENIED,
                startedAtMs = now - 120_000L,
                endedAtMs = now - 30_000L
            )
        )

        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long) = 2L
        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> {
            reads.incrementAndGet()
            return sessions.map { it.copy(useDayId = useDayId) }
        }
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = sessions.map {
            it.copy(useDayId = useDayId, useDayGenerationStartedAtMs = generationStartedAtMs)
        }
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    /** Delivers [settings] once and then stays subscribed, so no second value ever arrives. */
    private class OneValueInput(private val settings: Settings) : AppRuleSettingsInput {
        override val updates: Flow<Settings> = flow {
            emit(settings)
            awaitCancellation()
        }

        override suspend fun readCurrent(): Settings = settings
    }

    private class Fixture(mode: ManagerMode) : AutoCloseable {
        val service = FlakyNotificationService(mode).also {
            it.attach(InstrumentationRegistry.getInstrumentation().targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        val publications = CopyOnWriteArrayList<LiveRuleNotificationModel>()
        private val sessions = SpentSessions(FIXED_WALL_CLOCK_MS)
        private val blocker: AppRuleBlocker

        init {
            val source = DeterministicForegroundObservationSource { trigger ->
                emptyFacts(trigger.requestedAtWallMs, trigger.requestedAtElapsedMs, trigger.kind)
            }
            blocker = AppRuleBlocker(
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = OneValueInput(deniedSettings()),
                        sessionRepository = sessions,
                        // The production effects ask for the notification manager too, to remove
                        // the rules off notice, and that must not count as a post attempt.
                        effects = NoEffects(),
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED) },
                            essentialReader = { emptySet() }
                        ),
                        foregroundObservationSource = source,
                        newWakeScheduler = { FakeWakeScheduler() },
                        newBlockOverlayWindows = { _, _, _ -> RecordingBlockOverlayWindows() }
                    )
                }
            ).apply {
                wallClockMsProvider = { FIXED_WALL_CLOCK_MS }
                notificationPublicationObserver = { publications += it }
            }
        }

        fun setupAndSettle() {
            onMain { blocker.setup(service) }
            awaitReady(blocker)
            // Setup may start more than one refresh. Wait until no job reads sessions any more.
            var last = -1
            while (sessions.reads.get() != last) {
                last = sessions.reads.get()
                Thread.sleep(QUIET_MS)
            }
            awaitQuiescent(blocker)
        }

        /** Refreshes, then waits until the publish task made its [expected]th post attempt. */
        fun refreshExpectingAttempts(expected: Int) {
            onMain { blocker.updateLiveNotification(DENIED) }
            val deadline = SystemClock.elapsedRealtime() + WAIT_MS
            while (service.attempts.get() < expected && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(5L)
            }
            awaitQuiescent(blocker)
        }

        /**
         * Refreshes and waits until the job has read its input, which is the last IO step before
         * the post decision. A post would then follow within one main task, which awaitQuiescent
         * covers.
         */
        fun refreshExpectingNoPost() {
            val before = sessions.reads.get()
            onMain { blocker.updateLiveNotification(DENIED) }
            val deadline = SystemClock.elapsedRealtime() + WAIT_MS
            while (sessions.reads.get() == before && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(5L)
            }
            check(sessions.reads.get() > before) { "the refresh never read its input" }
            Thread.sleep(QUIET_MS)
            awaitQuiescent(blocker)
        }

        override fun close() {
            onMain { blocker.onDestroy() }
            // The real notification manager took the posts of the working mode. Remove them so
            // the device keeps nothing from this test.
            val manager = InstrumentationRegistry.getInstrumentation().targetContext
                .getSystemService(NotificationManager::class.java)
            manager.cancel(FlakyNotificationService::class.java.simpleName.hashCode())
        }
    }

    private companion object {
        const val DENIED = "com.example.denied"
        const val GROUP = "denied-group"
        const val WAIT_MS = 10_000L
        const val QUIET_MS = 300L
        const val FIXED_WALL_CLOCK_MS = 1_800_000_000_000L

        fun deniedSettings() = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                appGroups = listOf(
                    AppRuleAppGroup(id = GROUP, name = "Denied", selectedPackages = listOf(DENIED))
                ),
                appRules = listOf(
                    AppRule(
                        id = "denied-rule",
                        name = "Denied rule",
                        weekdays = (0..6).toSet(),
                        startMinute = 0,
                        endMinute = 0,
                        scope = AppRuleScope.forGroup(GROUP),
                        allowedMinutes = 1L
                    )
                )
            )
        )

        fun emptyFacts(wallMs: Long, elapsedMs: Long, kind: ObservationKind) = ForegroundFacts(
            capturedAtWallMs = wallMs,
            capturedAtElapsedMs = elapsedMs,
            signal = SignalFact(kind = kind, eventPackage = null, eventWallMs = null, eventElapsedMs = null),
            activeRoot = ActiveRootFact(packageName = null, readState = ForegroundReadState.EMPTY),
            applicationWindows = ApplicationWindowsFact(
                packages = emptySet(),
                readState = ForegroundReadState.EMPTY
            ),
            displayState = DisplayState.UNLOCKED
        )
    }
}
