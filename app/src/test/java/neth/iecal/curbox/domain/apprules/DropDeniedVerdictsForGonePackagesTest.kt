package neth.iecal.curbox.domain.apprules

import org.junit.Assert.assertEquals
import org.junit.Test

class DropDeniedVerdictsForGonePackagesTest {
    private fun view(
        vararg visible: String,
        reliable: Boolean = true,
        display: DisplayState = DisplayState.UNLOCKED
    ) = ForegroundWindowView(display, visible.toSet(), reliable)

    private val deniedA = mapOf(A to false)

    private fun drop(
        verdicts: Map<String, Boolean>,
        view: ForegroundWindowView?,
        lastRealEventPackage: String? = null,
        activeRootPackage: String? = null,
        windowsRead: Boolean = true
    ) = dropDeniedVerdictsForGonePackages(
        verdicts,
        ForegroundPresenceEvidence(view, activeRootPackage, lastRealEventPackage),
        windowsRead
    )

    @Test
    fun deniedPackageMissingFromReliableUnlockedViewIsDropped() {
        assertEquals(emptyMap<String, Boolean>(), drop(deniedA, view(B)))
    }

    @Test
    fun controlDeniedPackageStillVisibleIsKept() {
        assertEquals(deniedA, drop(deniedA, view(A)))
    }

    @Test
    fun unreliableViewKeepsTheDenial() {
        assertEquals(deniedA, drop(deniedA, view(B, reliable = false)))
    }

    @Test
    fun missingViewKeepsTheDenial() {
        assertEquals(deniedA, drop(deniedA, null))
    }

    @Test
    fun keyguardViewKeepsTheDenial() {
        assertEquals(
            deniedA,
            drop(deniedA, view(B, display = DisplayState.KEYGUARD))
        )
    }

    @Test
    fun screenOffAndUnknownDisplayKeepTheDenial() {
        listOf(DisplayState.SCREEN_OFF, DisplayState.UNKNOWN).forEach { state ->
            assertEquals(
                deniedA,
                drop(deniedA, view(B, display = state))
            )
        }
    }

    @Test
    fun splitScreenWithBothAppsVisibleKeepsTheDenial() {
        assertEquals(deniedA, drop(deniedA, view(A, B)))
    }

    @Test
    fun allowedVerdictsAlwaysPassEvenWhenTheirPackageIsGone() {
        val verdicts = mapOf(A to true)
        assertEquals(verdicts, drop(verdicts, view(B)))
    }

    @Test
    fun onlyTheGoneDenialIsDroppedFromAMixedResult() {
        val verdicts = mapOf(A to false, B to false, C to true)
        assertEquals(
            mapOf(B to false, C to true),
            drop(verdicts, view(B))
        )
    }

    @Test
    fun lastRealEventOnTheDeniedPackageKeepsItWhenAReliableViewOmitsIt() {
        assertEquals(deniedA, drop(deniedA, view(B), A))
    }

    @Test
    fun lastRealEventOnAnotherPackageStillDropsTheGoneDenial() {
        assertEquals(emptyMap<String, Boolean>(), drop(deniedA, view(B), B))
    }

    @Test
    fun noLastRealEventBehavesAsViewOnly() {
        assertEquals(emptyMap<String, Boolean>(), drop(deniedA, view(B), null))
        assertEquals(deniedA, drop(deniedA, view(A), null))
    }

    @Test
    fun lastRealEventKeepsOnlyItsOwnPackageInAMixedResult() {
        val verdicts = mapOf(A to false, B to false)
        assertEquals(
            mapOf(A to false),
            drop(verdicts, view(C), A)
        )
    }

    @Test
    fun activeRootOnTheDeniedPackageKeepsItWhenAReliableViewOmitsItAndTheLastEventIsAnotherApp() {
        assertEquals(deniedA, drop(deniedA, view(B), lastRealEventPackage = B, activeRootPackage = A))
    }

    @Test
    fun activeRootOnTheDeniedPackageKeepsItWhenNoRealEventIsKnown() {
        // After a reconnect, screen wake, or user present the last real event is cleared.
        assertEquals(deniedA, drop(deniedA, view(B), lastRealEventPackage = null, activeRootPackage = A))
    }

    @Test
    fun controlActiveRootOnAnotherPackageStillDropsTheGoneDenial() {
        assertEquals(
            emptyMap<String, Boolean>(),
            drop(deniedA, view(B), lastRealEventPackage = B, activeRootPackage = B)
        )
    }

    @Test
    fun aRuleChangeDenialIsDroppedOnceAnotherAppIsInFrontEvenIfTheLastEventWasTheDeniedApp() {
        assertEquals(
            emptyMap<String, Boolean>(),
            drop(deniedA, view(B), lastRealEventPackage = A, activeRootPackage = B, windowsRead = false)
        )
    }

    @Test
    fun aRuleChangeDenialStaysWhileTheScreenDoesNotShowThatTheAppLeft() {
        val screens = mapOf(
            "the app is in front" to ForegroundPresenceEvidence(view(A), A, A),
            "the list omits the app in front" to ForegroundPresenceEvidence(view(B), A, A),
            "the app is behind a system window" to ForegroundPresenceEvidence(view(A), B, A),
            "a keyboard is in front and the list omits the app" to ForegroundPresenceEvidence(view(B), "keyboard", A),
            "nothing is known to be in front" to ForegroundPresenceEvidence(view(B), null, A),
            "the list is partial" to ForegroundPresenceEvidence(view(B, reliable = false), B, A),
            "nothing was read yet" to ForegroundPresenceEvidence(null, null, A)
        )
        val dropped = screens.filterValues { dropDeniedVerdictsForGonePackages(deniedA, it, windowsRead = false).isEmpty() }
        assertEquals(emptySet<String>(), dropped.keys)
    }

    @Test
    fun presenceEvidenceTracksActiveRootAndLastRealEventLikeTheWorker() {
        fun facts(kind: ObservationKind, eventPackage: String?, root: String?, rootState: ForegroundReadState) =
            ForegroundFacts(
                capturedAtWallMs = 1L,
                capturedAtElapsedMs = 1L,
                signal = SignalFact(kind, eventPackage, eventPackage?.let { 1L }, eventPackage?.let { 1L }),
                activeRoot = ActiveRootFact(root, rootState)
            )

        val afterEvent = ForegroundPresenceEvidence().after(
            facts(ObservationKind.REAL_EVENT, B, A, ForegroundReadState.AVAILABLE)
        )
        assertEquals(A, afterEvent.activeRootPackage)
        assertEquals(B, afterEvent.lastRealEventPackage)

        val afterRecheck = afterEvent.after(
            facts(ObservationKind.SYNTHETIC_RECHECK, null, null, ForegroundReadState.EMPTY)
        )
        assertEquals(null, afterRecheck.activeRootPackage)
        assertEquals(B, afterRecheck.lastRealEventPackage)

        // A recheck and a screen off can name a package too, but neither is a real event.
        listOf(ObservationKind.SYNTHETIC_RECHECK, ObservationKind.SCREEN_OFF).forEach { kind ->
            val after = afterEvent.after(facts(kind, A, null, ForegroundReadState.EMPTY))
            assertEquals(kind.name, B, after.lastRealEventPackage)
        }
    }

    private companion object {
        const val A = "com.example.a"
        const val B = "com.example.b"
        const val C = "com.example.c"
    }
}
