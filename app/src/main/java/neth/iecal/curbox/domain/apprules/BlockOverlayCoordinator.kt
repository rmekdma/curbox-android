package neth.iecal.curbox.domain.apprules

/**
 * What the worker saw of the screen when it produced a decision. The overlay lifts from these
 * raw window facts instead of from evidence classes: launcher, SystemUI, keyboard, and Curbox
 * screens all classify as "no verdict", yet only some of them mean the denied app is gone.
 *
 * [windowsReliable] is true only for a fresh, complete application window read. An empty or
 * partial read proves nothing about absence, so it never lifts a cover.
 */
data class ForegroundWindowView(
    val displayState: DisplayState,
    val applicationPackages: Set<String>,
    val windowsReliable: Boolean
) {
    companion object {
        /** Used when an outcome carries no window read, for example in older fixtures. */
        val UNOBSERVED = ForegroundWindowView(
            displayState = DisplayState.UNLOCKED,
            applicationPackages = emptySet(),
            windowsReliable = false
        )

        fun from(facts: ForegroundFacts): ForegroundWindowView {
            val windows = facts.applicationWindows
            return ForegroundWindowView(
                // Waiting for USER_PRESENT after the keyguard is already gone would leave the
                // denied app uncovered for the extra 300ms wait plus the next worker round.
                displayState = if (facts.keyguardLatchedAfterWake) DisplayState.UNLOCKED
                else facts.displayState,
                applicationPackages = windows.packages,
                windowsReliable = windows.readState == ForegroundReadState.AVAILABLE &&
                    windows.freshness == ApplicationWindowsFreshness.FRESH &&
                    windows.unknownSlotCount == 0 &&
                    windows.stalePackages.isEmpty()
            )
        }
    }
}

/** Package to allowed flag for each package the worker evaluated. */
internal fun DecisionOutcome.EnforcementOutcome.overlayVerdicts(): Map<String, Boolean> =
    packageDecisions.associate { it.packageName to it.isAllowed }

/** Window side of the overlay. Implementations must be idempotent and main thread only. */
interface BlockOverlayWindows {
    /** Covers [packageName]'s window, or refreshes the cover's bounds if already shown. */
    fun show(packageName: String)

    fun hide(packageName: String)
}

/**
 * Decides which denied apps stay covered and applies that to [windows].
 *
 * - A denied verdict covers the app at once.
 * - An allowed verdict for the covered app itself lifts at once.
 * - Any other sign that the app left (its window is missing from a reliable read) lifts only
 *   after [liftGraceMs] without the app coming back. Cold starts show short lived windows of
 *   other packages, for example Play services, before the app's own window settles.
 * - Keyguard and screen off remove every cover. After unlock, a removed app whose window is
 *   still listed is re-covered at once, before any verdict. Later changes follow the rules above.
 *   The memory lives only as long as this instance, so destroying the service forgets it.
 *
 * - The child can tap a cover to open the guardian screen. A tap first sends the app away with
 *   Home, then starts the screen. Starting it over the covered app instead lets the app pause,
 *   relaunch itself half a second later, and push the screen away. Starting it together with
 *   Home loses the race, because the screen can be recorded before Home and the launcher then
 *   covers it. So the start waits until a reliable window read no longer lists the app, with
 *   [OPEN_FALLBACK_MS] as the upper bound when no such read arrives. One start is pending at a
 *   time, and clear, screen off, keyguard, and an allowed verdict for the app cancel it.
 *
 *   Opening is fire and forget: the cover never waits for the screen to report that it opened,
 *   so a screen that never appears leaves the app covered. The existing rules do the rest. While
 *   the screen is in front the app window is gone from the list and the cover lifts after the
 *   grace period. If the screen is pushed away and the app is denied again, the next verdict
 *   covers it. Nothing here opens the screen except a tap, so there is no relaunch loop.
 *
 * Not thread safe. Call from the main thread.
 */
class BlockOverlayCoordinator(
    private val windows: BlockOverlayWindows,
    private val scheduleCheck: (delayMs: Long) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val sendHome: () -> Unit,
    /** Arms the [onOpenFallback] call. A new call replaces the previous one. */
    private val scheduleOpenFallback: (delayMs: Long) -> Unit,
    private val openGuardianScreen: (packageName: String) -> Unit,
    private val liftGraceMs: Long = LIFT_GRACE_MS
) {
    private val covered = linkedSetOf<String>()
    private val missingSinceMs = mutableMapOf<String, Long>()
    private val coveredBeforeKeyguard = linkedSetOf<String>()
    private var pendingOpen: String? = null
    /** False when the app was already leaving at the tap, so a window read cannot prove Home. */
    private var pendingOpenMayStartOnObservation = false
    /**
     * Apps whose guardian screen was started for the current cover. A second tap would send Home
     * and push that screen away while the cover still shows over it. Cleared once a reliable
     * read lists the app again (the screen never came, or it was pushed away) or the cover lifts.
     */
    private val startedFor = linkedSetOf<String>()

    fun onObservation(verdicts: Map<String, Boolean>, view: ForegroundWindowView, nowMs: Long) {
        if (view.displayState == DisplayState.SCREEN_OFF ||
            view.displayState == DisplayState.KEYGUARD
        ) {
            clear()
            return
        }
        recoverCoversRemovedByKeyguard(verdicts, view)
        if (view.windowsReliable) startedFor.removeAll(view.applicationPackages)
        verdicts.forEach { (packageName, allowed) ->
            if (allowed) {
                if (pendingOpen == packageName) pendingOpen = null
                missingSinceMs.remove(packageName)
                uncover(packageName)
            } else {
                missingSinceMs.remove(packageName)
                cover(packageName)
            }
        }
        var newlyMissing = false
        covered.toList().filter { it !in verdicts }.forEach { packageName ->
            if (view.windowsReliable && packageName !in view.applicationPackages) {
                if (missingSinceMs.putIfAbsent(packageName, nowMs) == null) newlyMissing = true
            } else {
                missingSinceMs.remove(packageName)
            }
        }
        if (newlyMissing) scheduleCheck(liftGraceMs)
        pendingOpen?.let { packageName ->
            // Only a reliable read proves the app is gone. Anything else waits for the fallback.
            if (pendingOpenMayStartOnObservation && packageName !in verdicts &&
                view.windowsReliable &&
                packageName !in view.applicationPackages
            ) {
                startPendingOpen()
            }
        }
    }

    /**
     * Called when the child taps the cover of [packageName]. Ignored if it is not covered or if
     * a start is already pending. Sends Home now and starts the guardian screen later.
     */
    fun onOpenGuardianRequested(packageName: String) {
        if (packageName !in covered || pendingOpen != null || packageName in startedFor) return
        pendingOpen = packageName
        pendingOpenMayStartOnObservation = packageName !in missingSinceMs
        try {
            sendHome()
            scheduleOpenFallback(OPEN_FALLBACK_MS)
        } catch (error: Throwable) {
            // The cover stays; the child can tap again. Never take the service down.
            pendingOpen = null
            onError(error)
        }
    }

    /** The bound on waiting for Home to show in a window read. Starts the pending screen. */
    fun onOpenFallback() {
        startPendingOpen()
    }

    private fun startPendingOpen() {
        val packageName = pendingOpen ?: return
        pendingOpen = null
        startedFor += packageName
        try {
            openGuardianScreen(packageName)
        } catch (error: Throwable) {
            onError(error)
        }
    }

    /** Lifts covers whose app has been missing for the whole grace period. */
    fun onCheck(nowMs: Long) {
        missingSinceMs.entries.toList()
            .filter { nowMs - it.value >= liftGraceMs }
            .forEach { (packageName, _) ->
                missingSinceMs.remove(packageName)
                uncover(packageName)
            }
    }

    /** Removes every cover. Covers removed this way are remembered for the next unlock. */
    fun clear() {
        missingSinceMs.clear()
        pendingOpen = null
        startedFor.clear()
        coveredBeforeKeyguard += covered
        covered.toList().forEach(::uncover)
    }

    /**
     * The first unlocked observation often has no verdict yet, because the worker needs a few
     * hundred milliseconds after unlock. Without this the denied app shows uncovered until then.
     * A remembered app is settled once a verdict decides it or a reliable read lists or omits it.
     */
    private fun recoverCoversRemovedByKeyguard(
        verdicts: Map<String, Boolean>,
        view: ForegroundWindowView
    ) {
        if (coveredBeforeKeyguard.isEmpty()) return
        coveredBeforeKeyguard.removeAll(verdicts.keys)
        if (!view.windowsReliable) return
        coveredBeforeKeyguard.toList().forEach { packageName ->
            if (packageName in view.applicationPackages) cover(packageName)
        }
        coveredBeforeKeyguard.clear()
    }

    private fun cover(packageName: String) {
        try {
            windows.show(packageName)
            covered += packageName
        } catch (error: Throwable) {
            // The next denied verdict retries. The overlay must never take the service down.
            onError(error)
        }
    }

    private fun uncover(packageName: String) {
        startedFor.remove(packageName)
        if (!covered.remove(packageName)) return
        try {
            windows.hide(packageName)
        } catch (error: Throwable) {
            onError(error)
        }
    }

    companion object {
        const val LIFT_GRACE_MS = 500L

        /** Device runs started the screen 50 to 300ms after Home without losing it. */
        const val OPEN_FALLBACK_MS = 300L
    }
}
