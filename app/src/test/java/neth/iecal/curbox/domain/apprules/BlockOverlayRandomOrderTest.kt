package neth.iecal.curbox.domain.apprules

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/** Plays random orders of results and timer calls, then lets the screen go quiet on Home. */
class BlockOverlayRandomOrderTest {
    @Test
    fun noCoverIsLeftOnceTheAppLeftAndTheScreenIsQuiet() {
        val left = (0 until 3_000).mapNotNull(::stepsThatLeaveACover)

        assertEquals("${left.size} orders left a cover, the shortest: ${left.minByOrNull { it.size }}", 0, left.size)
    }

    private fun stepsThatLeaveACover(seed: Int): List<String>? {
        val random = Random(seed)
        val steps = mutableListOf<String>()
        val covered = mutableSetOf<String>()
        var now = 0L
        var checkAt: Long? = null
        val coordinator = BlockOverlayCoordinator(
            windows = object : BlockOverlayWindows {
                override fun show(packageName: String) { covered += packageName }
                override fun hide(packageName: String) { covered -= packageName }
            },
            scheduleCheck = { checkAt = now + it },
            onError = { throw it },
            sendHome = {},
            scheduleOpen = {},
            openGuardianScreen = {},
            canOpenNow = { true }
        )

        fun runCheck(at: Long) {
            now = at
            checkAt = null
            // Handler delays and elapsed time are cut to whole milliseconds apart from each
            // other, so a check can read 1ms less than it waited. Seen on a tablet.
            val early = random.nextInt(20) == 0
            steps += if (early) "check 1ms early" else "check"
            coordinator.onCheck(if (early) at - 1L else at)
        }

        fun observe(step: String, verdicts: Map<String, Boolean>, packages: Set<String>, reliable: Boolean = true) {
            val at = now + random.nextLong(0L, 400L)
            while (true) runCheck(checkAt?.takeIf { it <= at } ?: break)
            now = at
            steps += step
            coordinator.onObservation(
                verdicts,
                ForegroundWindowView(DisplayState.UNLOCKED, packages, reliable),
                now
            )
        }

        fun denied() = observe("denied", mapOf(APP to false), setOf(APP))
        fun home() = observe("home", emptyMap(), setOf(LAUNCHER))

        denied()
        repeat(random.nextInt(0, 7)) {
            when (random.nextInt(4)) {
                0 -> denied()
                1 -> observe("app listed", emptyMap(), setOf(APP))
                2 -> observe("app in a partial list", emptyMap(), setOf(APP), reliable = false)
                else -> home()
            }
        }
        home()
        repeat(MAX_QUIET_CHECKS) { checkAt?.let(::runCheck) }

        return steps.takeIf { covered.isNotEmpty() }
    }

    private companion object {
        const val APP = "app"
        const val LAUNCHER = "launcher"
        const val MAX_QUIET_CHECKS = 20
    }
}
