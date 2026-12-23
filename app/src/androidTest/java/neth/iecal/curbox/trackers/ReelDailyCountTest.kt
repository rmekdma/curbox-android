package neth.iecal.curbox.trackers

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.ReelStatsDao
import neth.iecal.curbox.data.db.ReelStatsEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * The stored short video count of a day never goes down, even when reading it is late or fails.
 *
 * Every test uses its own in memory database, so the app's data is not touched. Only the read is
 * replaced. The order of the reads and writes is set by the test, not by waiting for some time.
 */
@RunWith(AndroidJUnit4::class)
class ReelDailyCountTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val stats = database.reelStatsDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var today = TODAY

    @After
    fun tearDown() {
        scope.cancel()
        database.close()
    }

    @Test
    fun aVideoCountedBeforeTheReadEndsIsAddedToTheStoredCount() = test {
        seed(TODAY, 5)
        val readStarted = CompletableDeferred<Unit>()
        val letTheReadGo = CompletableDeferred<Unit>()
        val count = dailyCount(object : ReelStatsDao by stats {
            override suspend fun getCount(date: String): Int? {
                readStarted.complete(Unit)
                letTheReadGo.await()
                return stats.getCount(date)
            }
        })
        val read = count.load()
        readStarted.await()

        count.countOne().join()

        assertEquals("stored count while the read is late", 6, stats.getCount(TODAY))
        letTheReadGo.complete(Unit)
        read.join()
        assertEquals("shown count after the late read", 6, count.count)
    }

    @Test
    fun aVideoCountedAfterAFailedReadIsAddedToTheStoredCount() = test {
        seed(TODAY, 5)
        val count = dailyCount(object : ReelStatsDao by stats {
            override suspend fun getCount(date: String): Int? = throw IOException("read blocked by the test")
        })
        count.load().join()

        count.countOne().join()

        assertEquals("stored count", 6, stats.getCount(TODAY))
        assertEquals("shown count", 6, count.count)
    }

    @Test
    fun aRereadThatReturnsAfterANewerWriteDoesNotLowerTheCount() = test {
        seed(TODAY, 5)
        var holdTheNextRead = false
        val readTaken = CompletableDeferred<Unit>()
        val letTheReadGo = CompletableDeferred<Unit>()
        val count = dailyCount(object : ReelStatsDao by stats {
            override suspend fun getCount(date: String): Int? {
                val stored = stats.getCount(date)
                if (holdTheNextRead) {
                    holdTheNextRead = false
                    readTaken.complete(Unit)
                    letTheReadGo.await()
                }
                return stored
            }
        })
        count.load().join()
        // A settings refresh reads the count again, and a video is counted before the read returns.
        holdTheNextRead = true
        val reread = count.load()
        readTaken.await()
        count.countOne().join()
        letTheReadGo.complete(Unit)
        reread.join()

        assertEquals("shown count after the old read returned", 6, count.count)
        count.countOne().join()
        assertEquals("stored count", 7, stats.getCount(TODAY))
    }

    @Test
    fun aVideoThatCouldNotBeStoredIsStoredWithTheNextOne() = test {
        seed(TODAY, 5)
        val count = dailyCount(stats)
        count.load().join()
        val sql = database.openHelper.writableDatabase
        for (write in listOf("INSERT", "UPDATE")) {
            sql.execSQL(
                "CREATE TRIGGER block_$write BEFORE $write ON reel_stats " +
                    "BEGIN SELECT RAISE(ABORT, 'write blocked by the test'); END"
            )
        }
        count.countOne().join()
        check(stats.getCount(TODAY) == 5) { "the write was not blocked" }
        for (write in listOf("INSERT", "UPDATE")) sql.execSQL("DROP TRIGGER block_$write")

        count.countOne().join()

        assertEquals("stored count", 7, stats.getCount(TODAY))
    }

    @Test
    fun aNewDayStartsFromZero() = test {
        seed(TODAY, 5)
        val count = dailyCount(stats)
        count.load().join()

        today = TOMORROW
        count.countOne().join()

        assertEquals("shown count on the new day", 1, count.count)
        assertEquals("stored count of the new day", 1, stats.getCount(TOMORROW))
        assertEquals("stored count of the old day", 5, stats.getCount(TODAY))
    }

    private fun dailyCount(dao: ReelStatsDao) = ReelDailyCount(dao, scope) { today }

    private suspend fun seed(date: String, count: Int) = stats.upsert(ReelStatsEntity(date, count))

    /** A step that never ends fails the test instead of hanging the run. */
    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(10_000L) { body() } }

    private companion object {
        const val TODAY = "2026-01-01"
        const val TOMORROW = "2026-01-02"
    }
}
