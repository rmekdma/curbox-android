package neth.iecal.curbox.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ArrivalOrdersTest {
    /** Two sources: a FIFO of two and a single message. Orders are the interleavings that keep a before b. */
    private fun twoSources(chooser: ArrivalChooser, ran: MutableList<String>) {
        val fifo = ArrayDeque(listOf("a", "b"))
        var singlePending = true
        while (fifo.isNotEmpty() || singlePending) {
            val options = buildList {
                fifo.firstOrNull()?.let(::add)
                if (singlePending) add("c")
            }
            val pick = chooser.choose(options)
            if (pick == "c") singlePending = false else fifo.removeFirst()
            ran += pick
        }
    }

    @Test
    fun interleavingsOfAFifoAndASingleMessageAreAllRunAndNeverReverseTheFifo() {
        val orders = exploreArrivalOrders(expectedOrders = 3) { chooser ->
            val ran = ArrayList<String>()
            twoSources(chooser, ran)
            assertTrue(ran.indexOf("a") < ran.indexOf("b"))
        }
        assertEquals(
            setOf(listOf("a", "b", "c"), listOf("a", "c", "b"), listOf("c", "a", "b")),
            orders.toSet()
        )
    }

    /** A message that exists only after its cause ran: x causes y, and y must follow x. */
    @Test
    fun aCausedMessageIsOfferedOnlyAfterItsCause() {
        val orders = exploreArrivalOrders(expectedOrders = 3) { chooser ->
            var xRan = false
            var yRan = false
            var zRan = false
            while (!(xRan && yRan && zRan)) {
                val options = buildList {
                    if (!xRan) add("x")
                    if (xRan && !yRan) add("y")
                    if (!zRan) add("z")
                }
                when (chooser.choose(options)) {
                    "x" -> xRan = true
                    "y" -> yRan = true
                    else -> zRan = true
                }
            }
        }
        assertEquals(
            setOf(listOf("x", "y", "z"), listOf("x", "z", "y"), listOf("z", "x", "y")),
            orders.toSet()
        )
    }

    @Test
    fun aWrongExpectedCountFailsAndNamesEveryOrder() {
        try {
            exploreArrivalOrders(expectedOrders = 4) { chooser -> twoSources(chooser, ArrayList()) }
            fail("a wrong expectation must fail")
        } catch (error: AssertionError) {
            assertTrue(error.message, "expected 4 orders but ran 3" in error.message.orEmpty())
            assertTrue(error.message, "[c, a, b]" in error.message.orEmpty())
        }
    }

    @Test
    fun aFailingOrderIsNamedInTheFailure() {
        try {
            exploreArrivalOrders(expectedOrders = 3) { chooser ->
                val ran = ArrayList<String>()
                twoSources(chooser, ran)
                assertTrue("c came last", ran.last() != "c")
            }
            fail("an order ending in c must fail")
        } catch (error: AssertionError) {
            assertTrue(error.message, "[a, b, c]" in error.message.orEmpty())
            assertTrue(error.message, "c came last" in error.message.orEmpty())
        }
    }
}
