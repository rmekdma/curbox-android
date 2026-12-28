package neth.iecal.curbox.utils

import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class TimeTools {
    companion object {
        /**
         * The key usage rows are stored under for [date]. It does not depend on the device language,
         * so a language change never hides stored usage.
         */
        fun dayKey(date: LocalDate): String = date.toString()

        /** The date of a key made by [dayKey], or null when [key] is not one. */
        fun parseDayKey(key: String): LocalDate? = runCatching { LocalDate.parse(key) }.getOrNull()

        /** The day a Material date picker reports as [pickedUtcMs], which is always midnight UTC. */
        fun pickedDay(pickedUtcMs: Long): LocalDate =
            Instant.ofEpochMilli(pickedUtcMs).atZone(ZoneOffset.UTC).toLocalDate()

        /** Every moment in [zone] from the first picked day to the end of the last one. */
        fun pickedDaysIn(zone: ZoneId, firstUtcMs: Long, lastUtcMs: Long): LongRange =
            pickedDay(firstUtcMs).atStartOfDay(zone).toInstant().toEpochMilli() until
                pickedDay(lastUtcMs).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        fun convertToMinutesFromMidnight(hour: Int, minute: Int): Int {
            return (hour * 60) + minute
        }

        fun convertMinutesTo24Hour(minutes: Int): Pair<Int, Int> {
            return Pair(minutes / 60, minutes % 60)
        }

        fun getCurrentDate(): String = dayKey(EnforcementClock.today())
        fun getPreviousDate(daysAgo: Long = 1): String = dayKey(EnforcementClock.today().minusDays(daysAgo))

        fun formatDate(timestamp: Long): String {
            val dateFormat = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault())
            return dateFormat.format(Date(timestamp))
        }



        fun formatTime(timeInMillis: Long, showSeconds: Boolean = true): String {
            val hours = timeInMillis / (1000 * 60 * 60)
            val minutes = (timeInMillis % (1000 * 60 * 60)) / (1000 * 60)
            val seconds = (timeInMillis % (1000 * 60)) / 1000

            return buildString {
                if (hours > 0) append("$hours hr")
                if (minutes > 0) append(" $minutes mins")
                if (showSeconds && seconds > 0) append(" $seconds secs")
            }.trim()
        }

        fun formatTimeInHHMM(millis: Long): String {
            val hours = TimeUnit.MILLISECONDS.toHours(millis)
            val minutes = TimeUnit.MILLISECONDS.toMinutes(millis) % 60
            val seconds = TimeUnit.MILLISECONDS.toSeconds(millis) % 60

            return if (hours > 0) {
                // Format as HH:mm:ss if there are hours
                String.format("%02d:%02d:%02d", hours, minutes, seconds)
            } else {
                // Format as mm:ss for shorter sessions
                String.format("%02d:%02d", minutes, seconds)
            }
        }
        fun formatTimeForWidget(timeInMillis: Long): String {
            val hours = timeInMillis / (1000 * 60 * 60)
            val minutes = (timeInMillis % (1000 * 60 * 60)) / (1000 * 60)

            return buildString {
                if (hours > 0) append("${hours}h ")
                if (minutes > 0L) append("${minutes}m")
                if (hours == 0L && minutes == 0L) append("<1m") // Handle case for less than 1 minute
            }.trim()
        }

        // Used for website usage stats (domain and per path breakdowns).
        fun formatDuration(timeInMillis: Long): String {
            val hours = timeInMillis / (1000 * 60 * 60)
            val minutes = (timeInMillis % (1000 * 60 * 60)) / (1000 * 60)

            return buildString {
                if (hours > 0) append("${hours}h ")
                if (minutes > 0L) append("${minutes}m")
                if (hours == 0L && minutes == 0L) append("<1m")
            }.trim()
        }


    }
}
