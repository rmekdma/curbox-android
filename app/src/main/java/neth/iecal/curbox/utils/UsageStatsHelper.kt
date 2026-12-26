package neth.iecal.curbox.utils

import android.content.Context
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.AppUsageEntity
import neth.iecal.curbox.data.db.RoomCurrentUseDaySessionRepository
import neth.iecal.curbox.data.db.WebsiteHourlyUsageCodec
import neth.iecal.curbox.data.db.WebsiteStatsEntity
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.CurrentUseDayUsageAggregator
import neth.iecal.curbox.domain.apprules.CurrentUseDayUsageRepository
import neth.iecal.curbox.ui.fragments.main.usage.AllAppsUsageFragment
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId

class UsageStatsHelper(context: Context) {

    private val database = AppDatabase.getInstance(context.applicationContext)
    private val dao = database.appUsageDao()
    private val websiteDao = database.websiteStatsDao()
    private val currentUseDayRepository: CurrentUseDayUsageRepository =
        RoomCurrentUseDaySessionRepository(
            database.foregroundSessionDao(),
            database.foregroundLaunchDao()
        )
    private val dataStore = DataStoreManager(context.applicationContext)

    /** The use-day clock set by the user. Read it again after a settings change. */
    suspend fun useDayCalculator(): UseDayCalculator = calculatorFor(dataStore.settings.first())

    /**
     * App usage of [useDay], most used first. A past use day is cut out of the calendar rows, so
     * its open counts are those of the calendar date.
     */
    suspend fun getForegroundStatsForUseDay(useDay: LocalDate): List<AllAppsUsageFragment.Stat> {
        val calculator = useDayCalculator()
        if (useDay.toString() == calculator.idAt(System.currentTimeMillis())) {
            return getForegroundStatsForCurrentUseDay()
        }
        val onDate = dao.getForDate(TimeTools.dayKey(useDay)).associateBy { it.packageName }
        val onNextDate = dao.getForDate(TimeTools.dayKey(useDay.plusDays(1))).associateBy { it.packageName }
        return (onDate.keys + onNextDate.keys).map { packageName ->
            val usage = CalendarHourlyUsage.ofUseDay(
                onDate[packageName]?.toDayUsage(),
                onNextDate[packageName]?.toDayUsage(),
                calculator.resetTime
            )
            AllAppsUsageFragment.Stat(
                packageName = packageName,
                totalTime = usage.totalMs,
                sessions = onDate[packageName]?.launchCount ?: 0,
                hourlyUsage = usage.hourlyMs
            )
        }.sortedByDescending { it.totalTime }
    }

    /** App usage summed over every use day from [first] to [last], both included. */
    suspend fun getForegroundStatsForUseDays(first: LocalDate, last: LocalDate): List<AllAppsUsageFragment.Stat> {
        val merged = HashMap<String, AllAppsUsageFragment.Stat>()
        var useDay = first
        while (!useDay.isAfter(last)) {
            for (stat in getForegroundStatsForUseDay(useDay)) {
                val sum = merged[stat.packageName]
                merged[stat.packageName] = if (sum == null) stat else AllAppsUsageFragment.Stat(
                    packageName = stat.packageName,
                    totalTime = sum.totalTime + stat.totalTime,
                    sessions = sum.sessions + stat.sessions,
                    hourlyUsage = LongArray(24) { sum.hourlyUsage[it] + stat.hourlyUsage[it] }
                )
            }
            useDay = useDay.plusDays(1)
        }
        return merged.values.sortedByDescending { it.totalTime }
    }

    /** Website usage of [useDay]. The rows are keyed by the use day, not by a stored date. */
    suspend fun getWebsiteStatsForUseDay(useDay: LocalDate): List<WebsiteStatsEntity> {
        val resetTime = useDayCalculator().resetTime
        val key = { row: WebsiteStatsEntity -> row.packageName to row.urlIdentifier }
        val onDate = websiteDao.getStatsForDate(TimeTools.dayKey(useDay)).associateBy(key)
        val onNextDate = websiteDao.getStatsForDate(TimeTools.dayKey(useDay.plusDays(1))).associateBy(key)
        return (onDate.keys + onNextDate.keys).mapNotNull { id ->
            val here = onDate[id]
            val next = onNextDate[id]
            val usage = CalendarHourlyUsage.ofUseDay(here?.toDayUsage(), next?.toDayUsage(), resetTime)
            // All of its time belongs to the use day before or after this one.
            if (usage.totalMs == 0L && (here == null || here.totalTime > 0L)) return@mapNotNull null
            (here ?: next)?.copy(
                date = TimeTools.dayKey(useDay),
                totalTime = usage.totalMs,
                hourlyUsage = WebsiteHourlyUsageCodec.encode(IntArray(24) { usage.hourlyMs[it].toInt() })
            )
        }.sortedByDescending { it.totalTime }
    }

    /** Current use-day rows are authoritative; past use days come from the calendar rows. */
    suspend fun getForegroundStatsForCurrentUseDay(
        nowMs: Long = System.currentTimeMillis()
    ): List<AllAppsUsageFragment.Stat> {
        val current = currentUseDayData(nowMs)
        return CurrentUseDayUsageAggregator.aggregate(
            sessions = current.sessions,
            launches = current.launches,
            nowMs = nowMs,
            zone = current.zone,
            generationStartedAtMs = current.generationStartedAtMs
        ).map { aggregate ->
            AllAppsUsageFragment.Stat(
                packageName = aggregate.packageName,
                totalTime = aggregate.totalTimeMs,
                sessions = aggregate.launchCount,
                hourlyUsage = aggregate.hourlyUsage
            )
        }
    }

    private suspend fun currentUseDayData(nowMs: Long): CurrentUseDayData {
        val settings = dataStore.settings.first()
        val calculator = calculatorFor(settings)
        val zone = calculator.zone
        val useDayId = calculator.idAt(nowMs)
        val generation = settings.useDayGenerationStartedAtMs
        return CurrentUseDayData(
            generationStartedAtMs = generation,
            zone = zone,
            sessions = currentUseDayRepository.sessionsForUseDay(useDayId, generation),
            launches = currentUseDayRepository.launchesForUseDay(useDayId, generation)
        )
    }

    private data class CurrentUseDayData(
        val generationStartedAtMs: Long,
        val zone: ZoneId,
        val sessions: List<ForegroundSession>,
        val launches: List<neth.iecal.curbox.domain.apprules.ForegroundLaunch>
    )

    private fun calculatorFor(settings: Settings): UseDayCalculator = ConfigurableUseDayCalculator(
        resetTime = runCatching {
            UseDayResetTime(settings.useDayResetHour, settings.useDayResetMinute)
        }.getOrDefault(UseDayResetTime())
    )

    private fun AppUsageEntity.toDayUsage() = CalendarDayUsage(totalTime, parseHourly(hourlyUsage))

    private fun WebsiteStatsEntity.toDayUsage(): CalendarDayUsage {
        val buckets = WebsiteHourlyUsageCodec.decode(hourlyUsage)
        return CalendarDayUsage(totalTime, LongArray(24) { buckets[it].toLong() })
    }

    private fun parseHourly(serialized: String?): LongArray {
        val result = LongArray(24)
        if (serialized.isNullOrEmpty()) return result
        val parts = serialized.split(',')
        for (i in 0 until minOf(24, parts.size)) {
            result[i] = parts[i].toLongOrNull() ?: 0L
        }
        return result
    }
}
