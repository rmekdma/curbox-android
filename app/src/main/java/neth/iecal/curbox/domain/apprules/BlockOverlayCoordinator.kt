package neth.iecal.curbox.domain.apprules

/**
 * What the worker saw of the screen when it produced a decision. The overlay lifts from these
 * raw window facts instead of from evidence classes: launcher, SystemUI, keyboard, and Curbox
 * screens all classify as "no verdict", yet only some of them mean the denied app is gone.
 *
 * [windowsReliable] is true only for a fresh, complete application window read. An empty or
 * partial read proves nothing about absence, so it never lifts a cover.
 *
 * [windowsRead] is false when nobody looked, as for a rule change. That says nothing about the
 * screen, so it neither starts nor cancels a pending lift.
 */
data class ForegroundWindowView(
    val displayState: DisplayState,
    val applicationPackages: Set<String>,
    val windowsReliable: Boolean,
    val windowsRead: Boolean = true
) {
    companion object {
        /** Default for fixtures that set no windows. Counts as an incomplete read. */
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

/**
 * Everything the caller has seen that the worker also counts as proof a package is on screen:
 * the window list ([view]), the active root ([activeRootPackage]), and the newest real
 * accessibility event ([lastRealEventPackage]). Each field mirrors one input of
 * [ForegroundEvidenceModule.classify] that can name a package to evaluate. One value keeps the
 * gate from being called with only some of them.
 *
 * Each caller keeps its own instance on one thread: the overlay on the main thread, the decision
 * worker on its queue. [view] is null and the packages are null before the first observation.
 */
internal data class ForegroundPresenceEvidence(
    val view: ForegroundWindowView? = null,
    val activeRootPackage: String? = null,
    val lastRealEventPackage: String? = null
) {
    /**
     * The evidence after [facts] was observed. The active root counts only when the read is
     * available, like the module. Only a REAL_EVENT with a package replaces the last real event
     * (essential packages too, so a system window event ends the trust in an older app). The
     * module also forgets it on a reconnect, screen wake, or user present, but the worker is
     * never sent those kinds, so forgetting it here could only make the gate weaker.
     */
    fun after(facts: ForegroundFacts): ForegroundPresenceEvidence {
        val root = facts.activeRoot.normalized()
        val signal = facts.signal.normalized()
        return ForegroundPresenceEvidence(
            view = ForegroundWindowView.from(facts),
            activeRootPackage = root.packageName
                ?.takeIf { root.readState == ForegroundReadState.AVAILABLE },
            lastRealEventPackage = signal.eventPackage
                ?.takeIf { signal.kind == ObservationKind.REAL_EVENT }
                ?: lastRealEventPackage
        )
    }

    /**
     * True only when this evidence proves [packageName] left the screen: a reliable read of an
     * unlocked display does not list it, and it is neither the active root nor the last real
     * event. The worker evaluates those two as visible even when the window list omits them (some
     * OEM lists omit the front app), so the list alone is no proof.
     */
    fun provesGone(packageName: String): Boolean =
        listOmits(packageName) &&
            packageName != activeRootPackage &&
            packageName != lastRealEventPackage

    /**
     * True when a reliable read of an unlocked display shows another listed application in front and
     * does not list [packageName]. A keyboard or the shade in front is no proof, because the app can
     * be behind it. Unlike [provesGone] it does not wait for a newer real event.
     */
    fun showsAnotherInFront(packageName: String): Boolean =
        listOmits(packageName) && activeRootPackage in view?.applicationPackages.orEmpty()

    private fun listOmits(packageName: String): Boolean {
        val view = view ?: return false
        return view.windowsReliable &&
            view.displayState == DisplayState.UNLOCKED &&
            packageName !in view.applicationPackages
    }
}

/**
 * Drops the denied verdicts whose package is known to be gone from the screen, so a result that
 * arrives after the user moved on does not cover, send Home, or open a guardian screen over the
 * new app. [latest] is the newest presence evidence the caller has observed.
 *
 * A denied package is dropped only when [latest] proves it gone
 * ([ForegroundPresenceEvidence.provesGone]). Everything else passes unchanged: allowed verdicts, a
 * missing or unreliable view, a locked display, and a package that is still visible (including one
 * side of a split screen). When the evidence cannot prove absence, the denial applies as before.
 *
 * Without [windowsRead] the denial names the app of the last real event, not one that was seen on
 * screen. That event cannot also vouch for the app, so another package in front is enough to drop it
 * ([ForegroundPresenceEvidence.showsAnotherInFront]). The reread that follows a rule change decides.
 */
internal fun dropDeniedVerdictsForGonePackages(
    verdicts: Map<String, Boolean>,
    latest: ForegroundPresenceEvidence,
    windowsRead: Boolean
): Map<String, Boolean> {
    return verdicts.filter { (packageName, isAllowed) ->
        isAllowed ||
            !(latest.provesGone(packageName) || !windowsRead && latest.showsAnotherInFront(packageName))
    }
}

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
 * - While an app stays covered, the screen is read again every [REREAD_MS]. An app can leave without
 *   another signal, and the cover would then stay over whatever is in front.
 * - Keyguard and screen off remove every cover. After unlock, a removed app whose window is
 *   still listed is re-covered at once, before any verdict. Later changes follow the rules above.
 *   The memory lives only as long as this instance, so destroying the service forgets it.
 *
 * A denied verdict also sends the app Home and, after a fixed [OPEN_DELAY_MS], opens the
 * guardian screen through the injected callbacks. The reasons for this order and delay are in
 * docs/architecture/app-rule-enforcement.md section 4.
 * - One start per denial: the app is remembered until its cover lifts, so later verdicts do
 *   not send Home again. A reopen after the cover lifted starts the flow again.
 * - One start is pending at a time. [clear], screen off, keyguard, and an allowed verdict for
 *   the app cancel it. The cover lifting after Home does not. If [canOpenNow] is false when
 *   the wait ends, the start is dropped and not remembered.
 * - Fire and forget: the cover never waits for the screen to report that it opened.
 *
 * Not thread safe. Call from the main thread.
 */
class BlockOverlayCoordinator(
    private val windows: BlockOverlayWindows,
    /** Arms one [onCheck] call after the delay. A new call replaces the previous one. */
    private val scheduleCheck: (delayMs: Long) -> Unit,
    /** Asks for a fresh read of the screen, which comes back through [onScreenRead] or [onObservation]. */
    private val readScreen: () -> Unit,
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
        if (view.windowsRead) trackMissing(view, nowMs, decided = verdicts.keys)
    }

    /**
     * Starts or cancels a pending lift from a screen read on main. Decisions, the keyguard, and
     * covers to put back stay with [onObservation].
     */
    fun onScreenRead(view: ForegroundWindowView, nowMs: Long) {
        if (view.displayState == DisplayState.UNLOCKED) trackMissing(view, nowMs, decided = emptySet())
    }

    private fun trackMissing(view: ForegroundWindowView, nowMs: Long, decided: Set<String>) {
        var newlyMissing = false
        covered.toList().filter { it !in decided }.forEach { packageName ->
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

    /**
     * Lifts covers whose app has been missing for the whole grace period, and checks again as long as
     * a cover is left.
     */
    fun onCheck(nowMs: Long) {
        missingSinceMs.entries.toList()
            .filter { nowMs - it.value >= liftGraceMs }
            .forEach { (packageName, _) ->
                missingSinceMs.remove(packageName)
                uncover(packageName)
            }
        if (covered.isEmpty()) return
        if (missingSinceMs.isEmpty()) {
            scheduleCheck(REREAD_MS)
            try {
                // Last, because a read that misses the app arms the earlier check for the lift.
                readScreen()
            } catch (error: Throwable) {
                onError(error)
            }
        } else {
            // The timer and [nowMs] use different clocks, so a check can come 1ms early.
            scheduleCheck(missingSinceMs.values.min() + liftGraceMs - nowMs)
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
            // A cover that is already up has its check armed.
            if (covered.isEmpty()) scheduleCheck(REREAD_MS)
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

        /** Longer than a normal lift, so a screen that does send signals is not read again. */
        const val REREAD_MS = 1_000L

        /**
         * Wait between Home and starting the guardian screen. Starting together with Home loses
         * the race (the screen is recorded before HOME). Delays of 50 to 300ms passed on devices;
         * 300ms was chosen.
         */
        const val OPEN_DELAY_MS = 300L
    }
}
