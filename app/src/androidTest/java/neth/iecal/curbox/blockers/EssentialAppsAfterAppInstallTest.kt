package neth.iecal.curbox.blockers

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import neth.iecal.curbox.data.models.AppRule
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
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A launcher installed while the rules are already applied is a home screen, not an app: the
 * rules must not cover it and its time must not count.
 *
 * Settings, sessions, package reads, screen facts and every effect are fakes. Nothing on the
 * device is opened, read or changed.
 */
@RunWith(AndroidJUnit4::class)
class EssentialAppsAfterAppInstallTest {
    @Test
    fun aNewLauncherIsNotCoveredOrSentHomeWhenTheDailyTimeIsUsedUp() {
        Fixture(allowedMinutes = 1L).use { fixture ->
            fixture.installNewLauncher()

            fixture.assertNewLauncherIsLeftAlone()
        }
    }

    /** The same steps with one saved setting after the install. The rules do deny other apps. */
    @Test
    fun aNewLauncherIsLeftAloneAfterAnotherSettingWasSaved() {
        Fixture(allowedMinutes = 1L).use { fixture ->
            fixture.installNewLauncher()
            fixture.saveAnotherSetting()

            fixture.assertNewLauncherIsLeftAlone()

            fixture.bringToFront(OTHER_APP)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)
            assertEquals(listOf(OTHER_APP), fixture.windows.shown.toList())
        }
    }

    @Test
    fun timeOnANewLauncherIsNotCounted() {
        Fixture(allowedMinutes = 60L).use { fixture ->
            fixture.installNewLauncher()

            fixture.bringToFront(NEW_LAUNCHER)
            awaitQuiescent(fixture.blocker)

            assertEquals(emptyList<String>(), fixture.sessions.started.toList())
        }
    }

    @Test
    fun timeOnANewLauncherIsNotCountedAfterAnotherSettingWasSaved() {
        Fixture(allowedMinutes = 60L).use { fixture ->
            fixture.installNewLauncher()
            fixture.saveAnotherSetting()

            fixture.bringToFront(NEW_LAUNCHER)
            awaitQuiescent(fixture.blocker)
            assertEquals(emptyList<String>(), fixture.sessions.started.toList())

            fixture.bringToFront(OTHER_APP)
            awaitQuiescent(fixture.blocker)
            assertEquals(listOf(OTHER_APP), fixture.sessions.started.toList())
        }
    }

    private class ChangingSettings(initial: Settings) : AppRuleSettingsInput {
        private val current = MutableStateFlow(initial)

        override suspend fun readCurrent(): Settings = current.value

        override val updates: Flow<Settings> get() = current

        fun change(change: (Settings) -> Settings) {
            current.value = change(current.value)
        }
    }

    private class RecordingEffects : AppRuleEffects {
        val homeCount = AtomicInteger()

        override fun pressHome() {
            homeCount.incrementAndGet()
        }

        override fun startActivity(intent: Intent) = Unit
    }

    /** Two minutes of [OTHER_APP] were already used today. */
    private class Sessions : CurrentUseDaySessionRepository {
        val started = CopyOnWriteArrayList<String>()
        private val now = System.currentTimeMillis()
        private val used = ForegroundSession(
            id = 1L,
            useDayId = "",
            packageName = OTHER_APP,
            startedAtMs = now - 150_000L,
            endedAtMs = now - 30_000L
        )

        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long {
            started += packageName
            return 2L
        }

        override suspend fun finishSession(id: Long, endedAtMs: Long) = Unit
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) = Unit
        override suspend fun sessionsForUseDay(useDayId: String) = listOf(used.copy(useDayId = useDayId))
        override suspend fun sessionsForUseDay(useDayId: String, generationStartedAtMs: Long) =
            listOf(used.copy(useDayId = useDayId, useDayGenerationStartedAtMs = generationStartedAtMs))

        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    private class Fixture(allowedMinutes: Long) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val service = RecordingService().also {
            it.attach(instrumentation.targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val settings = ChangingSettings(
            Settings(
                appRuleSnapshot = AppRuleSnapshot(
                    appRules = listOf(
                        AppRule(
                            id = "all-apps-rule",
                            name = "All apps rule",
                            weekdays = (0..6).toSet(),
                            startMinute = 0,
                            endMinute = 0,
                            scope = AppRuleScope.allApps(),
                            allowedMinutes = allowedMinutes
                        )
                    )
                )
            )
        )

        @Volatile private var front: String? = null
        @Volatile private var essential = setOf(OLD_LAUNCHER)
        private val essentialReads = AtomicInteger()
        val windows = RecordingBlockOverlayWindows()
        private val effects = RecordingEffects()
        val sessions = Sessions()
        val blocker: AppRuleBlocker

        init {
            val source = DeterministicForegroundObservationSource { trigger ->
                facts(trigger.requestedAtWallMs, trigger.requestedAtElapsedMs, trigger.kind, front)
            }
            val wakes = FakeWakeScheduler()
            blocker = AppRuleBlocker(
                ownerPost = MainHandlerOwnerPost(),
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = settings,
                        sessionRepository = sessions,
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(OTHER_APP) },
                            essentialReader = {
                                essentialReads.incrementAndGet()
                                essential
                            }
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { wakes },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                }
            )
            blocker.screenInteractiveProvider = { true }
            blocker.keyguardLockedProvider = { false }
            onMain { blocker.setup(service) }
            awaitReady(blocker)
            onMain { blocker.setupReceivers() }
            awaitQuiescent(blocker)
        }

        /** The new launcher joins the essential apps and the system reports the install. */
        fun installNewLauncher() {
            essential = setOf(OLD_LAUNCHER, NEW_LAUNCHER)
            val readsBefore = essentialReads.get()
            service.deliverPackageAdded()
            // The first read belongs to the package change. A second one follows only after
            // the blocker stored the first and looked at the screen again.
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (essentialReads.get() < readsBefore + 2) {
                check(SystemClock.elapsedRealtime() < deadline) { "the package change was not handled" }
                SystemClock.sleep(10L)
            }
            awaitQuiescent(blocker)
        }

        fun saveAnotherSetting() {
            settings.change {
                it.copy(keywordBlockerConfig = it.keywordBlockerConfig.copy(isActive = true))
            }
            SystemClock.sleep(SETTINGS_APPLY_MS)
            awaitQuiescent(blocker)
        }

        fun bringToFront(packageName: String) {
            front = packageName
            onMain {
                val event = AccessibilityFrameworkTestObjects.createEvent(
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                )
                try {
                    event.packageName = packageName
                    blocker.doAppRuleCheck(event)
                } finally {
                    AccessibilityFrameworkTestObjects.releaseEvent(event)
                }
            }
        }

        fun assertNewLauncherIsLeftAlone() {
            bringToFront(NEW_LAUNCHER)
            awaitQuiescent(blocker)

            assertEquals("covered apps", emptyList<String>(), windows.shown.toList())
            assertEquals("Home presses", 0, effects.homeCount.get())
        }

        fun awaitHome() {
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (effects.homeCount.get() == 0) {
                check(SystemClock.elapsedRealtime() < deadline) { "Home was never sent" }
                SystemClock.sleep(10L)
            }
        }

        override fun close() {
            onMain { blocker.onDestroy() }
        }
    }

    private companion object {
        const val OLD_LAUNCHER = "com.example.oldlauncher"
        const val NEW_LAUNCHER = "com.example.newlauncher"
        const val OTHER_APP = "com.example.other"

        /** The settings collector is not tracked by [awaitQuiescent]. */
        const val SETTINGS_APPLY_MS = 500L

        fun facts(wallMs: Long, elapsedMs: Long, kind: ObservationKind, front: String?): ForegroundFacts {
            val eventPackage = front.takeIf { kind == ObservationKind.REAL_EVENT }
            val readState = if (front == null) ForegroundReadState.EMPTY else ForegroundReadState.AVAILABLE
            return ForegroundFacts(
                capturedAtWallMs = wallMs,
                capturedAtElapsedMs = elapsedMs,
                signal = SignalFact(
                    kind = kind,
                    eventPackage = eventPackage,
                    eventWallMs = eventPackage?.let { wallMs },
                    eventElapsedMs = eventPackage?.let { elapsedMs }
                ),
                activeRoot = ActiveRootFact(packageName = front, readState = readState),
                applicationWindows = ApplicationWindowsFact(
                    packages = setOfNotNull(front),
                    readState = readState
                ),
                displayState = DisplayState.UNLOCKED
            )
        }
    }
}
