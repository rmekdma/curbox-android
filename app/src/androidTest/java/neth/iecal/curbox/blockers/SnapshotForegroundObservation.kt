package neth.iecal.curbox.blockers

import neth.iecal.curbox.domain.apprules.ActiveRootFact
import neth.iecal.curbox.domain.apprules.AndroidForegroundObservationSource
import neth.iecal.curbox.domain.apprules.ApplicationWindowsFact
import neth.iecal.curbox.domain.apprules.DisplayState
import neth.iecal.curbox.domain.apprules.ForegroundFacts
import neth.iecal.curbox.domain.apprules.ForegroundObservationSource
import neth.iecal.curbox.domain.apprules.ForegroundReadState
import neth.iecal.curbox.domain.apprules.ObservationTrigger
import neth.iecal.curbox.domain.apprules.SignalFact
import kotlinx.coroutines.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Feeds a test's scripted window snapshots to [AppRuleBlocker] through the production
 * observation seam. Inject [source] through the blocker's deps factory:
 * `DefaultAppRuleDepsFactory.create(host, ctx).copy(foregroundObservationSource = source)`.
 * A blocker that never runs `setup` has no deps yet, so its fixture sets the field once.
 *
 * The snapshots are raw reads, as the framework would return them. They go through the production
 * [AndroidForegroundObservationSource], including its window provenance cache, so a later empty
 * or partial read carries the earlier resolved packages as stale. The blocker's old provider path
 * skipped that cache and always left stalePackages empty. The event time rule is applied by the
 * production source around [source]'s fact provider, not here.
 * Display state is explicit because a test knows it. The blocker's own screen and keyguard
 * providers still serve its non observation reads.
 */
internal class SnapshotForegroundObservation(
    private val activeWindow: () -> AppRuleBlocker.ActiveWindowSnapshot,
    private val applicationWindows: () -> AppRuleBlocker.ApplicationWindowSnapshot,
    private val displayState: () -> DisplayState
) {
    /** Failures the production source caught while reading the scripted snapshots. */
    val errors = CopyOnWriteArrayList<Throwable>()

    val source: ForegroundObservationSource = AndroidForegroundObservationSource(
        factProvider = ::facts,
        errorReporter = { errors += it }
    )

    private fun facts(trigger: ObservationTrigger): ForegroundFacts {
        // Each read fails on its own, as the blocker's old reads did, so one failing lambda does
        // not turn the other facts into failures.
        val active = read(AppRuleBlocker.ActiveWindowSnapshot(packageName = null, readFailed = true)) {
            activeWindow()
        }
        val windows = read(
            AppRuleBlocker.ApplicationWindowSnapshot(
                packages = emptySet(),
                hasApplicationWindow = false,
                hasUnknownApplicationWindow = true,
                providerFailed = true
            )
        ) { applicationWindows() }
        val display = read(DisplayState.UNKNOWN) { displayState() }
        return ForegroundFacts(
            capturedAtWallMs = trigger.requestedAtWallMs,
            capturedAtElapsedMs = trigger.requestedAtElapsedMs,
            signal = SignalFact(
                kind = trigger.kind,
                eventPackage = trigger.eventPackage,
                eventWallMs = trigger.eventPackage?.let { trigger.requestedAtWallMs },
                eventElapsedMs = trigger.eventPackage?.let { trigger.requestedAtElapsedMs }
            ),
            activeRoot = ActiveRootFact(
                packageName = active.packageName,
                readState = when {
                    active.readFailed -> ForegroundReadState.FAILED
                    active.packageName == null -> ForegroundReadState.EMPTY
                    else -> ForegroundReadState.AVAILABLE
                }
            ),
            applicationWindows = windows.toFact(),
            displayState = display
        )
    }

    private inline fun <T> read(failed: T, block: () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        // The blocker's old reads and the production source both rethrow cancellation, so a
        // test that scripts a cancelling read still reaches the blocker's own boundary.
        throw error
    } catch (error: Throwable) {
        errors += error
        failed
    }

    private fun AppRuleBlocker.ApplicationWindowSnapshot.toFact(): ApplicationWindowsFact =
        ApplicationWindowsFact(
            packages = packages,
            unknownSlotCount = unknownSlotCount,
            readState = when {
                providerFailed -> ForegroundReadState.FAILED
                !hasApplicationWindow -> ForegroundReadState.EMPTY
                else -> ForegroundReadState.AVAILABLE
            },
            freshness = freshness,
            stalePackages = stalePackages
        )

    companion object {
        /** Same mapping as the blocker's display read, minus its screen on latch. */
        fun displayStateOf(interactive: Boolean, keyguardLocked: Boolean): DisplayState = when {
            !interactive -> DisplayState.SCREEN_OFF
            keyguardLocked -> DisplayState.KEYGUARD
            else -> DisplayState.UNLOCKED
        }
    }
}
