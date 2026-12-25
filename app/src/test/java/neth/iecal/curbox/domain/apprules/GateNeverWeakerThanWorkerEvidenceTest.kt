package neth.iecal.curbox.domain.apprules

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The FO1 gate ([dropDeniedVerdictsForGonePackages] fed by [ForegroundPresenceEvidence.after])
 * must never drop a denial for a package that the worker's real evidence classifier
 * ([ForegroundEvidenceModule.classify]) still treats as present.
 *
 * "Present" means classify returned the package as Visible, or as Unknown with
 * EVALUATE_FAIL_CLOSED. Those are the only outcomes the worker evaluates for a package.
 *
 * What is enumerated, per sequence (one fresh [AndroidForegroundObservationSource] each):
 * - One or two captures, each captured through the source's real `capture`, so the window
 *   provenance cache and its invalidation come from production. Both sides get the same facts, in
 *   order. The kinds are the ones `AppRuleBlocker.submitForegroundDecision` is called with and the
 *   only ones that feed the gate evidence: REAL_EVENT and SYNTHETIC_RECHECK (with raw root and
 *   window facts) and SCREEN_OFF (facts built by the source).
 * - Optionally one SCREEN_OFF right before the last observation.
 * - Optionally one REFRESH runtime publication after everything else. It reaches the worker only,
 *   with no root and no windows, and does not update the gate evidence, so the property is checked
 *   against what the worker classifies after it.
 *
 * The essential package appears as an event, an active root and a window, so a launcher or system
 * window event that replaces the last real event is covered.
 *
 * The gate is asked as for a result that read the windows. A rule change result reads none, and its
 * denial is dropped on less proof on purpose ([DropDeniedVerdictsForGonePackagesTest]).
 *
 * What is not enumerated: RECONNECT, SCREEN_WAKE and USER_PRESENT, because production never
 * submits them as foreground decisions. Sequences over two captures: what both sides carry
 * forward is the last real event and the last complete window list, and one earlier capture sets
 * either. A locked display before the last capture, since nothing carries the display forward.
 * FAILED window reads, which both sides treat like an unknown slot. SCREEN_OFF and REFRESH in the
 * same sequence with two captures.
 */
class GateNeverWeakerThanWorkerEvidenceTest {

    // region alphabet

    private data class Raw(
        val packages: Set<String>,
        val unknownSlots: Int,
        val state: ForegroundReadState
    ) {
        fun fact() = ApplicationWindowsFact(
            packages = packages,
            unknownSlotCount = unknownSlots,
            readState = state,
            freshness = ApplicationWindowsFreshness.FRESH
        )

        override fun toString() = "windows=$state${packages.sorted()}+${unknownSlots}unknown"
    }

    private data class Sig(val kind: ObservationKind, val pkg: String?, val ageMs: Long) {
        override fun toString() = if (pkg == null) "$kind" else "$kind($pkg, eventAge=${ageMs}ms)"
    }

    private data class Root(val pkg: String?, val state: ForegroundReadState) {
        override fun toString() = "root=$state($pkg)"
    }

    private sealed interface Obs {
        val gapMs: Long
    }

    private data class Capture(
        val sig: Sig,
        val root: Root,
        val raw: Raw,
        val display: DisplayState,
        override val gapMs: Long
    ) : Obs {
        override fun toString() = "+${gapMs}ms $sig $root $raw display=$display"
    }

    private data class ScreenOff(val pkg: String?, override val gapMs: Long) : Obs {
        override fun toString() = "+${gapMs}ms SCREEN_OFF(${pkg})"
    }

    /** The runtime publication: worker only, no root, no windows, no gate evidence update. */
    private data class Refresh(override val gapMs: Long) : Obs {
        override fun toString() = "+${gapMs}ms REFRESH publication (worker only)"
    }

    private class Alphabet(
        val signals: List<Sig>,
        val roots: List<Root>,
        val windows: List<Raw>,
        val displays: List<DisplayState>,
        val gaps: List<Long>,
        val screenOffPackages: List<String?>,
        val refreshGaps: List<Long>
    ) {
        fun captures(first: Boolean, last: Boolean): List<Obs> = buildList {
            val gapChoices = if (first) listOf(0L) else gaps
            val displayChoices = if (last) displays else displays.take(1)
            for (sig in signals) for (root in roots) for (raw in windows)
                for (disp in displayChoices) for (gap in gapChoices) add(Capture(sig, root, raw, disp, gap))
        }

        fun screenOffs(first: Boolean): List<Obs> =
            screenOffPackages.flatMap { pkg -> (if (first) listOf(0L) else listOf(gaps.first())).map { ScreenOff(pkg, it) } }

        fun refreshes(): List<Obs> = refreshGaps.map { Refresh(it) }
    }

    private val alphabet = Alphabet(
        signals = listOf(
            Sig(ObservationKind.REAL_EVENT, A, 0L),
            Sig(ObservationKind.REAL_EVENT, A, 6_000L),
            Sig(ObservationKind.REAL_EVENT, B, 0L),
            Sig(ObservationKind.REAL_EVENT, E, 0L),
            Sig(ObservationKind.SYNTHETIC_RECHECK, null, 0L)
        ),
        roots = listOf(
            Root(null, ForegroundReadState.EMPTY),
            Root(A, ForegroundReadState.AVAILABLE),
            Root(B, ForegroundReadState.AVAILABLE),
            Root(E, ForegroundReadState.AVAILABLE),
            // A recycle failure leaves a package name next to a FAILED state.
            Root(A, ForegroundReadState.FAILED)
        ),
        windows = listOf(
            Raw(emptySet(), 0, ForegroundReadState.EMPTY),
            Raw(emptySet(), 1, ForegroundReadState.AVAILABLE),
            Raw(setOf(A), 0, ForegroundReadState.AVAILABLE),
            Raw(setOf(A), 1, ForegroundReadState.AVAILABLE),
            Raw(setOf(B), 0, ForegroundReadState.AVAILABLE),
            Raw(setOf(E), 0, ForegroundReadState.AVAILABLE)
        ),
        displays = listOf(
            DisplayState.UNLOCKED,
            DisplayState.KEYGUARD
        ),
        gaps = listOf(1_000L, 10_000L),
        screenOffPackages = listOf(A),
        refreshGaps = listOf(10_000L)
    )

    // endregion

    // region evaluation

    private class Evaluation(
        val outcomes: List<ForegroundEvidenceOutcome>,
        val evidence: ForegroundPresenceEvidence
    )

    private val policy = ForegroundEvidencePolicySnapshot(setOf(E))

    private fun evaluate(observations: List<Obs>): Evaluation {
        val module = ForegroundEvidenceModule()
        val errors = mutableListOf<Throwable>()
        var pending: Capture? = null
        // The provider stands in for the framework reads and builds the signal the way
        // captureAndroidFacts does; everything after it is the real source.
        val source = AndroidForegroundObservationSource(
            factProvider = { trigger ->
                val step = pending!!
                ForegroundFacts(
                    capturedAtWallMs = trigger.requestedAtWallMs,
                    capturedAtElapsedMs = trigger.requestedAtElapsedMs,
                    signal = SignalFact(
                        kind = trigger.kind,
                        eventPackage = trigger.eventPackage,
                        eventWallMs = trigger.eventPackage?.let { trigger.requestedAtWallMs },
                        eventElapsedMs = trigger.eventPackage?.let { trigger.requestedAtElapsedMs }
                    ),
                    activeRoot = ActiveRootFact(step.root.pkg, step.root.state),
                    applicationWindows = step.raw.fact(),
                    displayState = step.display
                )
            },
            errorReporter = { errors += it }
        )
        var evidence = ForegroundPresenceEvidence()
        var now = START_MS
        var outcomes = emptyList<ForegroundEvidenceOutcome>()
        for ((index, observation) in observations.withIndex()) {
            now += observation.gapMs
            val facts = when (observation) {
                is Capture -> {
                    pending = observation
                    val sig = observation.sig
                    source.capture(
                        ObservationTrigger(
                            sourceOrderIdentity = SourceOrderIdentity(index + 1L),
                            kind = sig.kind,
                            eventPackage = sig.pkg,
                            requestedAtWallMs = now,
                            requestedAtElapsedMs = now,
                            eventElapsedMs = if (sig.kind == ObservationKind.REAL_EVENT && sig.pkg != null) {
                                now - sig.ageMs
                            } else {
                                null
                            }
                        )
                    )
                }
                is ScreenOff -> source.capture(
                    ObservationTrigger(
                        sourceOrderIdentity = SourceOrderIdentity(index + 1L),
                        kind = ObservationKind.SCREEN_OFF,
                        eventPackage = observation.pkg,
                        requestedAtWallMs = now,
                        requestedAtElapsedMs = now
                    )
                )
                // Built as AppRuleBlocker.submitRuntimePublication does.
                is Refresh -> ForegroundFacts(
                    capturedAtWallMs = now,
                    capturedAtElapsedMs = now,
                    signal = SignalFact(kind = ObservationKind.REFRESH),
                    displayState = DisplayState.UNLOCKED
                ).normalized()
            }
            check(errors.isEmpty()) { "observation source reported ${errors.first()}" }
            outcomes = module.classify(facts, policy).outcomes
            if (observation !is Refresh) evidence = evidence.after(facts)
        }
        return Evaluation(outcomes, evidence)
    }

    private fun Evaluation.workerSees(packageName: String): Boolean = outcomes.any {
        (it is ForegroundEvidenceOutcome.Visible && it.packageName == packageName) ||
            (it is ForegroundEvidenceOutcome.Unknown && it.candidatePackage == packageName &&
                it.decisionPermission == DecisionPermission.EVALUATE_FAIL_CLOSED)
    }

    private fun gateKeeps(packageName: String, evidence: ForegroundPresenceEvidence): Boolean =
        dropDeniedVerdictsForGonePackages(mapOf(packageName to false), evidence, windowsRead = true)
            .containsKey(packageName)

    // endregion

    // region enumeration

    private enum class Slot { CAPTURE, SCREEN_OFF, REFRESH }

    private class Stats {
        var cases = 0L
        val violations = mutableListOf<Pair<String, List<Obs>>>()
        var violationCount = 0L
        var gateDrops = 0L
        var keptOnlyByLastRealEvent = 0L
        var keptOnlyByActiveRoot = 0L
        var failClosedKeptOnlyByLastRealEvent = 0L
        var seenAfterScreenOff = 0L
        var seenAfterRefresh = 0L
    }

    /**
     * Slot layouts for 1..[maxLength] foreground captures, shortest first. The optional SCREEN_OFF
     * and REFRESH come together only with one capture, to stay inside the time budget.
     */
    private fun layouts(maxLength: Int): List<List<Slot>> = buildList {
        for (length in 1..maxLength) for (screenOff in listOf(false, true)) for (refresh in listOf(false, true)) {
            if (screenOff && refresh && length > 1) continue
            add(buildList {
                repeat(length - 1) { add(Slot.CAPTURE) }
                if (screenOff) add(Slot.SCREEN_OFF)
                add(Slot.CAPTURE)
                if (refresh) add(Slot.REFRESH)
            })
        }
    }.sortedBy { it.size }

    /** Visits every sequence of every layout. Violations are collected shortest first. */
    private fun enumerate(alphabet: Alphabet, maxLength: Int): Stats {
        val stats = Stats()
        for (layout in layouts(maxLength)) {
            val lastCapture = layout.lastIndexOf(Slot.CAPTURE)
            val options = layout.mapIndexed { index, slot ->
                when (slot) {
                    Slot.CAPTURE -> alphabet.captures(first = index == 0, last = index == lastCapture)
                    Slot.SCREEN_OFF -> alphabet.screenOffs(first = index == 0)
                    Slot.REFRESH -> alphabet.refreshes()
                }
            }
            val current = arrayOfNulls<Obs>(layout.size)
            fun visit(position: Int) {
                if (position == layout.size) {
                    @Suppress("UNCHECKED_CAST")
                    check(stats, layout, (current as Array<Obs>).toList())
                    return
                }
                for (observation in options[position]) {
                    current[position] = observation
                    visit(position + 1)
                }
            }
            visit(0)
        }
        return stats
    }

    private fun check(stats: Stats, layout: List<Slot>, observations: List<Obs>) {
        val result = evaluate(observations)
        for (packageName in listOf(A, B)) {
            stats.cases++
            val workerSees = result.workerSees(packageName)
            val gateKeeps = gateKeeps(packageName, result.evidence)
            if (workerSees && !gateKeeps) {
                stats.violationCount++
                if (stats.violations.size < MAX_REPORTED) {
                    stats.violations += packageName to observations
                }
            }
            if (packageName != A) continue
            if (!gateKeeps) stats.gateDrops++
            if (workerSees && Slot.SCREEN_OFF in layout && layout.last() != Slot.REFRESH) stats.seenAfterScreenOff++
            if (workerSees && layout.last() == Slot.REFRESH) stats.seenAfterRefresh++
            if (workerSees && gateKeeps) {
                val evidence = result.evidence
                if (!gateKeeps(packageName, evidence.copy(lastRealEventPackage = null))) {
                    stats.keptOnlyByLastRealEvent++
                    val failClosed = result.outcomes.any {
                        it is ForegroundEvidenceOutcome.Unknown && it.candidatePackage == packageName
                    }
                    if (failClosed) stats.failClosedKeptOnlyByLastRealEvent++
                }
                if (!gateKeeps(packageName, evidence.copy(activeRootPackage = null))) {
                    stats.keptOnlyByActiveRoot++
                }
            }
        }
    }

    private fun describe(observations: List<Obs>) =
        observations.mapIndexed { index, step -> "  [${index + 1}] $step" }.joinToString("\n")

    // JUnit makes one instance per test, so the enumeration is cached across instances.
    private val enumerated: Stats get() = synchronized(GateNeverWeakerThanWorkerEvidenceTest) {
        cached ?: run {
            val started = System.nanoTime()
            enumerate(alphabet, maxLength = 2).also {
                println("GATE_ENUM ${it.cases} cases in " +
                    "${(System.nanoTime() - started) / 1_000_000} ms")
                cached = it
            }
        }
    }

    // endregion

    private fun assertNoViolation(stats: Stats) {
        if (stats.violationCount == 0L) return
        val (packageName, observations) = stats.violations.first()
        throw AssertionError(
            "gate dropped a denial for $packageName that classify still treats as present. " +
                "${stats.violationCount} violating cases in ${stats.cases}. " +
                "Shortest failing sequence (${observations.size} observations):\n${describe(observations)}"
        )
    }

    @Test
    fun gateNeverDropsAPackageTheWorkerStillSees() = assertNoViolation(enumerated)

    @Test
    fun enumerationIsNotVacuous() {
        val stats = enumerated
        assertTrue("gate never drops A", stats.gateDrops > 0)
        assertTrue("A never survives only through the last real event", stats.keptOnlyByLastRealEvent > 0)
        assertTrue("A never survives only through the active root", stats.keptOnlyByActiveRoot > 0)
        assertTrue("worker never sees A after a SCREEN_OFF", stats.seenAfterScreenOff > 0)
        assertTrue("worker never sees A after a REFRESH", stats.seenAfterRefresh > 0)
        assertTrue(
            "A is never Unknown(EVALUATE_FAIL_CLOSED) and kept only through the last real event",
            stats.failClosedKeptOnlyByLastRealEvent > 0
        )
    }

    companion object {
        private var cached: Stats? = null
        const val A = "com.example.a"
        const val B = "com.example.b"
        const val E = "com.android.essential"
        private const val START_MS = 100_000L
        private const val MAX_REPORTED = 20
    }
}
