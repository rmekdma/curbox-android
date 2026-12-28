package neth.iecal.curbox.utils

/** [times] are the proceeds still inside the window at [now], oldest first as stored. */
class RecentProceeds(val now: Long, val times: List<Long>)

/** [history] is the stored comma separated list of proceed times in epoch milliseconds. */
fun recentProceeds(history: String, windowMinutes: Long): RecentProceeds {
    val now = System.currentTimeMillis()
    val windowMillis = windowMinutes * 60_000L
    return RecentProceeds(
        now,
        history.split(",").mapNotNull { it.toLongOrNull() }.filter { now - it < windowMillis }
    )
}
