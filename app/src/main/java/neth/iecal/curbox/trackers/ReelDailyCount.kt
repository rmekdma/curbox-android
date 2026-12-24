package neth.iecal.curbox.trackers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import neth.iecal.curbox.data.db.ReelStatsDao
import neth.iecal.curbox.services.FeatureFailures
import neth.iecal.curbox.utils.TimeTools

/**
 * Today's short video count. [count] changes at once, and the database work runs in [scope].
 * The returned jobs end when that work is done.
 *
 * The stored count only grows: each counted video is added to it. [count] is for display. It
 * never goes down within a day, and it can be behind the stored count until a read or a write
 * returns. A video that could not be stored is added again with the next one, for as long as
 * this object lives.
 */
class ReelDailyCount(
    private val dao: ReelStatsDao,
    private val scope: CoroutineScope,
    private val today: () -> String = { TimeTools.getCurrentDate() }
) {
    @Volatile
    var count = 0
        private set
    private var countDate = today()

    /** Videos not stored yet, by the day they were watched. */
    private val unsaved = mutableMapOf<String, Int>()

    /** Reads today's stored count. A failed read keeps [count] as it is. */
    fun load(): Job = scope.launch {
        val date = startDay()
        try {
            raiseTo(date, dao.getCount(date) ?: 0)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            FeatureFailures.report(error)
        }
    }

    /** Counts one more video and stores it. */
    fun countOne(): Job {
        synchronized(this) {
            val date = startDay()
            count++
            unsaved.merge(date, 1, Int::plus)
        }
        return scope.launch { storeUnsaved() }
    }

    private suspend fun storeUnsaved() {
        val days = synchronized(this) { unsaved.keys.toList() }
        for (day in days) {
            // Taken out before the write, so a write running at the same time cannot add it twice.
            val amount = synchronized(this) { unsaved.remove(day) } ?: continue
            try {
                raiseTo(day, dao.addCount(day, amount))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                synchronized(this) { unsaved.merge(day, amount, Int::plus) }
                FeatureFailures.report(error)
            }
        }
    }

    @Synchronized
    private fun startDay(): String {
        val date = today()
        if (date != countDate) {
            count = 0
            countDate = date
        }
        return date
    }

    /** A value read or written for another day is dropped. */
    @Synchronized
    private fun raiseTo(date: String, stored: Int) {
        if (date == countDate) count = maxOf(count, stored)
    }
}
