package neth.iecal.curbox.blockers

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import neth.iecal.curbox.domain.apprules.ObservationKind
import neth.iecal.curbox.domain.apprules.SignalFact
import neth.iecal.curbox.testing.AccessibilityFrameworkTestObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Enforcement seen only through its ports. Facts come in through the observation source and
 * settings through the real DataStore. What goes out is a cover on the windows port and Home on
 * the effects port. Nothing here reaches into the blocker.
 */
@RunWith(AndroidJUnit4::class)
class AppRuleEnforcementThroughPortsTest {
    @Test
    fun deniedAppComingToTheFrontIsCoveredAndSentHomeOnce() {
        Fixture().use { fixture ->
            fixture.bringToFront(DENIED)
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun allowedAppComingToTheFrontIsNeitherCoveredNorSentHome() {
        Fixture().use { fixture ->
            fixture.bringToFront(ALLOWED)
            awaitQuiescent(fixture.blocker)

            assertTrue("the source was never asked about $ALLOWED", ALLOWED in fixture.askedAbout)
            assertTrue(fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())
        }
    }

    @Test
    fun settingsChangeThatDeniesTheFrontAppCoversItAndSendsHomeOnce() {
        val input = ChangingSettings(Settings())
        Fixture(input).use { fixture ->
            fixture.bringToFront(DENIED)
            awaitQuiescent(fixture.blocker)
            assertTrue("no rule yet, so nothing is covered", fixture.windows.shown.isEmpty())
            assertEquals(0, fixture.effects.homeCount.get())

            input.change(Settings(appRuleSnapshot = deniedAppRule()))
            fixture.awaitHome()
            awaitQuiescent(fixture.blocker)

            assertEquals(listOf(DENIED), fixture.windows.shown.toList())
            assertEquals(1, fixture.effects.homeCount.get())
        }
    }

    /** Settings the test drives. Nothing here touches the DataStore. */
    private class ChangingSettings(initial: Settings) : AppRuleSettingsInput {
        private val current = MutableStateFlow(initial)

        override suspend fun readInitial(): Settings = current.value

        override suspend fun readCurrent(): Settings = current.value

        override val updates: Flow<Settings> get() = current

        fun change(settings: Settings) {
            current.value = settings
        }
    }

    private class RecordingEffects : AppRuleEffects {
        val homeCount = AtomicInteger()
        val started = CopyOnWriteArrayList<Intent>()

        override fun pressHome() {
            homeCount.incrementAndGet()
        }

        override fun startActivity(intent: Intent) {
            started += intent
        }
    }

    /** One spent session of [DENIED] today, so its one minute allowance is gone. */
    private class SpentSessions(now: Long) : CurrentUseDaySessionRepository {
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
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> =
            sessions.map { it.copy(useDayId = useDayId) }
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = sessions.map {
            it.copy(useDayId = useDayId, useDayGenerationStartedAtMs = generationStartedAtMs)
        }
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) = Unit
    }

    /** With [fakeSettings] the blocker reads no DataStore and the rule is not written to it. */
    private class Fixture(private val fakeSettings: AppRuleSettingsInput? = null) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val service = RecordingService().also {
            it.attach(instrumentation.targetContext)
            it.lastBackPressTimeStamp = 0L
        }
        private val originalSnapshot = runBlocking {
            service.dataStoreManager.settings.first().appRuleSnapshot
        }

        @Volatile private var front: String? = null
        val askedAbout = CopyOnWriteArrayList<String>()
        val windows = RecordingBlockOverlayWindows()
        val effects = RecordingEffects()
        val blocker: AppRuleBlocker

        init {
            if (fakeSettings == null) {
                runBlocking {
                    check(service.dataStoreManager.updateAppRuleSnapshot(deniedAppRule())) {
                        "could not store the rule"
                    }
                }
            }
            val now = System.currentTimeMillis()
            val source = DeterministicForegroundObservationSource { trigger ->
                trigger.eventPackage?.let(askedAbout::add)
                facts(trigger.requestedAtWallMs, trigger.requestedAtElapsedMs, trigger.kind, front)
            }
            blocker = AppRuleBlocker(
                depsFactory = { host, context ->
                    DefaultAppRuleDepsFactory.create(host, context).copy(
                        settingsInput = fakeSettings ?: DataStoreAppRuleSettingsInput(host.dataStoreManager),
                        sessionRepository = SpentSessions(now),
                        packageScopeReader = AppRulePackageScopeReader(
                            launchableReader = { setOf(DENIED, ALLOWED) },
                            essentialReader = { emptySet() }
                        ),
                        foregroundObservationSource = source,
                        effects = effects,
                        newWakeScheduler = { FakeWakeScheduler() },
                        newBlockOverlayWindows = { _, _, _ -> windows }
                    )
                }
            )
            instrumentation.runOnMainSync { blocker.setup(service) }
            awaitReady(blocker)
        }

        fun bringToFront(packageName: String) {
            front = packageName
            instrumentation.runOnMainSync {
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

        fun awaitHome() {
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (effects.homeCount.get() == 0 && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(10L)
            }
            assertTrue("Home was never sent", effects.homeCount.get() > 0)
        }

        override fun close() {
            try {
                instrumentation.runOnMainSync { blocker.onDestroy() }
            } finally {
                if (fakeSettings == null) {
                    runCatching {
                        runBlocking { service.dataStoreManager.updateAppRuleSnapshot(originalSnapshot) }
                    }
                }
            }
        }
    }

    private companion object {
        const val DENIED = "com.example.denied"
        const val ALLOWED = "com.example.allowed"
        const val GROUP = "denied-group"

        fun deniedAppRule() = AppRuleSnapshot(
            appGroups = listOf(AppRuleAppGroup(id = GROUP, name = "Denied", selectedPackages = listOf(DENIED))),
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
