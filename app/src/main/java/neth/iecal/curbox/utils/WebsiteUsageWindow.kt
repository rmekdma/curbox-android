package neth.iecal.curbox.utils

import neth.iecal.curbox.data.db.WebsiteHourlyUsageCodec
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToLong

object WebsiteUsageWindow {
    /**
     * Website time of [rows] since [startMs]. [endMs] is now, so everything stored in the running
     * hour was used before it. Only the hour in which the window starts is counted by its share,
     * because a row keeps no finer time than the hour.
     */
    fun sum(rows: Collection<WebsiteStatsEntity>, startMs: Long, endMs: Long): Long {
        if (endMs <= startMs) return 0L
        val zone = ZoneId.systemDefault()
        var total = 0.0
        rows.forEach { row ->
            val date = runCatching {
                LocalDate.parse(row.date, TimeTools.dayKeyFormatter())
            }.getOrNull() ?: return@forEach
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
                val bucketEnd = date.atTime(hour, 0).plusHours(1)
                    .atZone(zone).toInstant().toEpochMilli()
                val usedUntil = minOf(endMs, bucketEnd)
                val overlap = (usedUntil - maxOf(startMs, bucketStart)).coerceAtLeast(0L)
                if (overlap > 0L) {
                    total += buckets[hour] * (overlap.toDouble() / (usedUntil - bucketStart))
                }
            }
        }
        return total.roundToLong()
    }
}
