package neth.iecal.curbox.trackers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import neth.iecal.curbox.data.db.ReelStatsDao
import neth.iecal.curbox.data.db.ReelStatsEntity
import neth.iecal.curbox.utils.TimeTools

/**
 * Today's short video count. [count] changes at once, and the database work runs in [scope].
 * The returned jobs end when that work is done.
 */
class ReelDailyCount(
    private val dao: ReelStatsDao,
    private val scope: CoroutineScope,
    private val today: () -> String = { TimeTools.getCurrentDate() }
) {
    var count = 0
        private set
    private var countDate = today()

    /** Reads today's stored count. */
    fun load(): Job = scope.launch {
        try {
            countDate = today()
            count = dao.getCount(countDate) ?: 0
        } catch (_: Exception) {
            count = 0
        }
    }

    /** Counts one more video and stores it. */
    fun countOne(): Job {
        val date = today()
        if (date != countDate) {
            count = 0
            countDate = date
        }
        count++
        return scope.launch {
            try {
                dao.upsert(ReelStatsEntity(date = date, count = count))
            } catch (_: Exception) { }
        }
    }
}
