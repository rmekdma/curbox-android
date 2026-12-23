package neth.iecal.curbox.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Rows a dead process left open are closed for past use days too, not only for today. */
@RunWith(AndroidJUnit4::class)
class OpenSessionRecoveryTest {
    private val database = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext,
        AppDatabase::class.java
    ).build()
    private val repository = RoomCurrentUseDaySessionRepository(database.foregroundSessionDao())

    @After
    fun closeDatabase() = database.close()

    @Test
    fun recoveryThroughTodayDiscardsTheOpenTailOfEarlierUseDays() = runBlocking {
        val earlier = repository.startSession("2026-08-16", "com.example.a", 1_000L)
        val yesterday = repository.startSession("2026-08-17", "com.example.b", 2_000L)
        val today = repository.startSession("2026-08-18", "com.example.c", 3_000L)
        val closed = repository.startSession("2026-08-17", "com.example.d", 4_000L)
        repository.finishSession(closed, 9_000L)
        val later = repository.startSession("2026-08-19", "com.example.e", 5_000L)

        repository.recoverOpenSessionsThrough("2026-08-18")

        val dao = database.foregroundSessionDao()
        assertEquals(
            listOf(1_000L, 2_000L, 3_000L, 9_000L, null),
            listOf(earlier, yesterday, today, closed, later).map { dao.getById(it)?.endedAtMs }
        )
    }
}
