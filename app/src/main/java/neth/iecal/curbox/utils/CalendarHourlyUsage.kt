package neth.iecal.curbox.utils

/**
 * Usage of one calendar date, as the statistics tables keep it: a total and 24 clock hours, all
 * in milliseconds. An old row can have a total that its hours do not explain.
 */
class CalendarDayUsage(val totalMs: Long, val hourlyMs: LongArray)

/** Usage of one use day. [hourlyMs] is indexed by clock hour, so hour 1 is the night at its end. */
class UseDayUsage(val totalMs: Long, val hourlyMs: LongArray)

object CalendarHourlyUsage {
    /**
     * Usage of the use day that starts on calendar date D at [resetTime] and ends on D+1 at the
     * same time. [onDate] is the usage of D and [onNextDate] that of D+1; null means none.
     *
     * Nothing is lost or counted twice across use days. The tables keep no finer time than the
     * hour, so when [resetTime] is inside an hour, that hour is shared out by minutes. Time that
     * no hour explains stays with D.
     */
    fun ofUseDay(
        onDate: CalendarDayUsage?,
        onNextDate: CalendarDayUsage?,
        resetTime: UseDayResetTime
    ): UseDayUsage {
        val hourly = LongArray(24)
        for (hour in 0 until 24) {
            val here = onDate?.hourlyMs?.get(hour) ?: 0L
            val next = onNextDate?.hourlyMs?.get(hour) ?: 0L
            hourly[hour] = (here - beforeReset(here, hour, resetTime)) + beforeReset(next, hour, resetTime)
        }
        val unexplained = onDate?.let { (it.totalMs - it.hourlyMs.sum()).coerceAtLeast(0L) } ?: 0L
        return UseDayUsage(totalMs = hourly.sum() + unexplained, hourlyMs = hourly)
    }

    private fun beforeReset(usedMs: Long, hour: Int, resetTime: UseDayResetTime): Long = when {
        hour < resetTime.hour -> usedMs
        hour == resetTime.hour -> usedMs * resetTime.minute / 60
        else -> 0L
    }
}
