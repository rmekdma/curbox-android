package neth.iecal.curbox.testing

/** Where a scenario takes its next decision. [options] are the messages that may arrive next. */
fun interface ArrivalChooser {
    /** Returns one of [options], which is never empty. Equal options at the same point must repeat on replay. */
    fun choose(options: List<String>): String
}

/**
 * Runs [scenario] once for every order in which its messages can arrive, and returns the orders.
 *
 * The scenario decides what may arrive next: it offers only the first pending message of each
 * source, so a source that posts in FIFO order is never reversed, and a message it causes is
 * offered only after its cause ran. Calling [ArrivalChooser.choose] until no option is left
 * therefore walks exactly the linear extensions of that partial order. Each run builds its own
 * world; the helper re-runs the scenario from scratch and replays earlier choices, so no state
 * is shared between orders.
 *
 * Fails when [expectedOrders] is not the number of orders found, and when a scenario run throws.
 * Both messages print the order, so a failure can be replayed by hand.
 */
fun exploreArrivalOrders(
    expectedOrders: Int,
    scenario: (ArrivalChooser) -> Unit
): List<List<String>> {
    val found = ArrayList<List<String>>()
    var replay = emptyList<Int>()
    while (true) {
        val taken = ArrayList<Int>()
        val optionCounts = ArrayList<Int>()
        val labels = ArrayList<String>()
        val chooser = ArrivalChooser { options ->
            require(options.isNotEmpty()) { "no option to choose from after ${labels.joinToString()}" }
            require(options.toSet().size == options.size) { "options repeat a label: $options" }
            val depth = labels.size
            val index = if (depth < replay.size) replay[depth] else 0
            check(index < options.size) {
                "the scenario is not deterministic: at step $depth after ${labels.joinToString()} " +
                    "it offered $options, one fewer than before"
            }
            taken += index
            optionCounts += options.size
            options[index].also { labels += it }
        }
        try {
            scenario(chooser)
        } catch (error: Throwable) {
            throw AssertionError(
                "order ${found.size + 1} failed: [${labels.joinToString(", ")}]: ${error.message}",
                error
            )
        }
        found += labels.toList()
        val next = (taken.indices.reversed()).firstOrNull { taken[it] + 1 < optionCounts[it] }
            ?: break
        replay = taken.subList(0, next) + (taken[next] + 1)
    }
    if (found.size != expectedOrders) {
        throw AssertionError(
            "expected $expectedOrders orders but ran ${found.size}:\n" +
                found.joinToString("\n") { "  [${it.joinToString(", ")}]" }
        )
    }
    return found
}
