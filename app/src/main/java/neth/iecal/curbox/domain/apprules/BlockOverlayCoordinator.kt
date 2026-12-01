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
 * - A denied verdict also sends the app away with Home and starts the guardian screen later,
 *   with no tap. Home stops the app's sound and, afterwards, Android blocks the app from
 *   relaunching itself over the screen. Starting the screen over the covered app instead lets
 *   the app pause, relaunch half a second later, and push the screen away. Starting it together
 *   with Home loses the race, because the screen can be recorded before Home and the launcher
 *   then covers it. So the start waits a fixed [OPEN_DELAY_MS] after Home, and no window read
 *   shortens that wait. One start is pending at a time. Clear, screen off, keyguard, and an
 *   allowed verdict for the app cancel it. The cover lifting because Home worked does not.
 *   When the wait ends and [canOpenNow] is false, the start is dropped.
 *
 *   One start per denial: after it, the app is remembered until its cover lifts, so later
 *   verdicts do not send Home again, even ones read before Home that still list the app. A child
 *   who reopens the app after the cover lifted gets Home and the screen again; nothing repeats
 *   on its own. If Home does not move the app, it stays covered and no second Home is sent.
 *
 *   Opening is fire and forget: the cover never waits for the screen to report that it opened,
 *   so a screen that never appears leaves the app covered. The existing rules do the rest. While
 *   the screen is in front the app window is gone from the list and the cover lifts after the
 *   grace period. If the screen is pushed away and the app is denied again, the next verdict
 *   covers it and starts the flow again.
 *
 * Not thread safe. Call from the main thread.
 */
class BlockOverlayCoordinator(
    private val windows: BlockOverlayWindows,
    private val scheduleCheck: (delayMs: Long) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val sendHome: () -> Unit,
    /** Arms one [onOpenDelayElapsed] call after the delay. A new call replaces the previous one. */
    private val scheduleOpen: (delayMs: Long) -> Unit,
    private val openGuardianScreen: (packageName: String) -> Unit,
    /** False while the screen is off or the keyguard is locked. A pending start is then dropped. */
    private val canOpenNow: () -> Boolean,
    private val liftGraceMs: Long = LIFT_GRACE_MS
) {
    private val covered = linkedSetOf<String>()
    private val missingSinceMs = mutableMapOf<String, Long>()
    private val coveredBeforeKeyguard = linkedSetOf<String>()
    private var pendingOpen: String? = null
    /**
     * Apps whose guardian screen was started for the current cover. A second Home would push that
     * screen away, and late outcomes read before Home can still list the app as denied. Cleared
     * only when the cover lifts or is cleared, so one denial starts one screen.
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
        verdicts.forEach { (packageName, allowed) ->
            if (allowed) {
                if (pendingOpen == packageName) pendingOpen = null
                missingSinceMs.remove(packageName)
                uncover(packageName)
            } else {
                missingSinceMs.remove(packageName)
                cover(packageName)
                if (packageName in covered) startOpen(packageName)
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
    }

    /**
     * Sends Home now and starts the guardian screen later, for a denied app that is covered.
     * Ignored while a start is pending or already done for this cover.
     */
    private fun startOpen(packageName: String) {
        if (pendingOpen != null || packageName in startedFor) return
        pendingOpen = packageName
        try {
            sendHome()
            scheduleOpen(OPEN_DELAY_MS)
        } catch (error: Throwable) {
            // The next denied verdict retries. Never take the service down.
            pendingOpen = null
            onError(error)
        }
    }

    /** Called [OPEN_DELAY_MS] after Home. Starts the pending screen, if it is still pending. */
    fun onOpenDelayElapsed() {
        val packageName = pendingOpen ?: return
        pendingOpen = null
        try {
            // The timer can fire late after the screen went off (CPU suspend), before the screen
            // off cleanup reaches this class. A screen started then is never seen. It is not
            // remembered in startedFor, so the denial that is still active may start it later.
            if (!canOpenNow()) return
            startedFor += packageName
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

        /**
         * Wait between Home and starting the guardian screen. Starting together with Home loses
         * the race (the screen is recorded before HOME). Delays of 50 to 300ms passed on devices;
         * 300ms was chosen.
         */
        const val OPEN_DELAY_MS = 300L
    }
}
