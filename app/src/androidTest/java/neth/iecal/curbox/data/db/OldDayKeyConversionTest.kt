package neth.iecal.curbox.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.utils.TimeTools
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Usage that an older version stored under a date in the device language is still found. */
@RunWith(AndroidJUnit4::class)
class OldDayKeyConversionTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val day = LocalDate.of(2026, 12, 26)
    private val language = Locale.getDefault()

    @Before
    fun useKorean() = Locale.setDefault(Locale.KOREA)

    @After
    fun tearDown() {
        Locale.setDefault(language)
        database.close()
    }

    @Test
    fun everyKindOfUsageIsFoundUnderTheNewKey() = runBlocking {
        seed("26 12월 2026")

        open()
        open()

        val key = TimeTools.dayKey(day)
        assertEquals(1_000L, database.appUsageDao().getForDate(key).single().totalTime)
        val site = database.websiteStatsDao().getStatsForDate(key).single()
        assertEquals(2_000L, site.totalTime)
        assertArrayEquals(byteArrayOf(0, 0, 7, 0), site.hourlyUsage)
        assertEquals(3, database.reelStatsDao().getCount(key))
        assertEquals(4_000L, database.reelUsageStatsDao().getForDate(key).single().totalTime)
    }

    @Test
    fun aDateInAnotherLanguageDoesNotStopTheRest() = runBlocking {
        seed("26 December 2026")
        seed("26 12월 2026")

        open()

        assertEquals(3, database.reelStatsDao().getCount(TimeTools.dayKey(day)))
        assertEquals(3, database.reelStatsDao().getCount("26 December 2026"))
    }

    @Test
    fun theDateIsReadTheWayOlderVersionsWroteIt() {
        // The text this device really writes, in case its month names differ from the ones above.
        val written = day.format(DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.getDefault()))
        seed(written)

        open()

        assertEquals(3, runBlocking { database.reelStatsDao().getCount(TimeTools.dayKey(day)) })
    }

    private fun open() = OldDayKeyConversion.onOpen(database.openHelper.writableDatabase)

    private fun seed(date: String) {
        val db = database.openHelper.writableDatabase
        db.execSQL(
            "INSERT INTO app_usage_stats (date, packageName, totalTime, hourlyUsage, launchCount, lastUsed) " +
                "VALUES (?, 'app', 1000, '', 0, 0)", arrayOf(date)
        )
        db.execSQL(
            "INSERT INTO website_stats (date, packageName, urlIdentifier, domain, totalTime, lastVisited, hourlyUsage) " +
                "VALUES (?, 'browser', 'site', 'site', 2000, 0, X'00000700')", arrayOf(date)
        )
        db.execSQL("INSERT INTO reel_stats (date, count) VALUES (?, 3)", arrayOf(date))
        db.execSQL(
            "INSERT INTO reel_usage_stats (date, packageName, totalTime, reelCount, lastUpdated) " +
                "VALUES (?, 'reels', 4000, 0, 0)", arrayOf(date)
        )
    }
}
