package neth.iecal.curbox.utils

import neth.iecal.curbox.data.db.WebsiteHourlyUsageCodec
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import java.time.Instant
import java.time.ZoneId

object WebsiteUsageWindow {
    /**
     * Website time of [rows] since [startMs], where [endMs] is now. A row keeps no finer time than
     * the hour, so in the hour in which the window starts, time used before it counts too, up to
     * the time since the window opened. A limit can come early this way, but never late.
     */
    fun sum(rows: Collection<WebsiteStatsEntity>, startMs: Long, endMs: Long): Long {
        if (endMs <= startMs) return 0L
        val zone = ZoneId.systemDefault()
        var total = 0L
        val usedByHour = mutableMapOf<Long, Long>()
        rows.forEach { row ->
            val date = TimeTools.parseDayKey(row.date) ?: return@forEach
            val buckets = WebsiteHourlyUsageCodec.decode(row.hourlyUsage)
            if (row.hourlyUsage.isEmpty()) {
                // Pre-migration rows have no buckets. Attribute them only when their last visit
                // falls in this window instead of charging every future linked interval.
                if (row.lastVisited in startMs until endMs) total += row.totalTime
                return@forEach
            }
            for (hour in 0 until 24) {
                if (buckets[hour] == 0) continue
                val bucketStart = date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
                usedByHour.merge(bucketStart, buckets[hour].toLong(), Long::plus)
            }
        }
        for ((hourStart, used) in usedByHour) {
            val hourEnd = Instant.ofEpochMilli(hourStart).atZone(zone).plusHours(1).toInstant().toEpochMilli()
            val open = minOf(endMs, hourEnd) - maxOf(startMs, hourStart)
            total += minOf(used, open.coerceAtLeast(0L))
        }
        return total
    }
}
