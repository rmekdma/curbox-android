package neth.iecal.curbox.api

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.ForegroundSessionEntity
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.UsageStatsHelper
import neth.iecal.curbox.utils.getDefaultLauncherPackageName
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** SCREENTIME_TODAY follows the current use day and leaves out what the usage screen leaves out. */
class ScreentimeTodayTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dao = AppDatabase.getInstance(context).foregroundSessionDao()
    private val inserted = mutableListOf<Long>()

    @After
    fun deleteInsertedSessions() = runBlocking<Unit> { dao.deleteByIds(inserted) }

    @Test
    fun countsAppSessionsOfTheUseDayButNotTheLauncher() = runBlocking {
        val before = minutesToday()

        insertSession("com.example.screentime", minutes = 30)
        insertSession(checkNotNull(getDefaultLauncherPackageName(context.packageManager)), minutes = 20)

        assertEquals(before + 30, minutesToday())
    }

    private suspend fun minutesToday(): Int =
        checkNotNull(CurboxApiCommands.queryState(context, "SCREENTIME_TODAY"))
            .getValue(CurboxApiContract.VAR_SCREENTIME).toInt()

    private suspend fun insertSession(packageName: String, minutes: Int) {
        val now = System.currentTimeMillis()
        val settings = DataStoreManager.getSettingsDataStore(context, Gson()).data.first()
        inserted += dao.insert(
            ForegroundSessionEntity(
                useDayId = UsageStatsHelper(context).useDayCalculator().idAt(now),
                packageName = packageName,
                startedAtMs = now - minutes * 60_000L,
                endedAtMs = now,
                useDayGenerationStartedAtMs = settings.useDayGenerationStartedAtMs
            )
        )
    }
}
