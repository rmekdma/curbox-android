package neth.iecal.curbox.data.models

data class TimeInterval(
    var startHour: Int = 9,
    var startMinute: Int = 0,
    var endHour: Int = 17,
    var endMinute: Int = 0
)

/**
 * Whether [minuteOfDay] is in [start, end). An interval that ends before it starts crosses
 * midnight, and both of its halves belong to the day listing it.
 */
fun TimeInterval.contains(minuteOfDay: Int): Boolean {
    val start = startHour * 60 + startMinute
    val end = endHour * 60 + endMinute
    return if (start <= end) minuteOfDay in start until end
    else minuteOfDay >= start || minuteOfDay < end
}

fun MutableList<TimeInterval>.fixOvernightInterval(interval: TimeInterval): Boolean {
    val start = interval.startHour * 60 + interval.startMinute
    val end = interval.endHour * 60 + interval.endMinute

    if (start > end) {
        val index = indexOf(interval)
        if (index != -1) {
            removeAt(index)
            add(index, TimeInterval(interval.startHour, interval.startMinute, 24, 0))
            add(index + 1, TimeInterval(0, 0, interval.endHour, interval.endMinute))
            return true
        }
    }
    return false
}
