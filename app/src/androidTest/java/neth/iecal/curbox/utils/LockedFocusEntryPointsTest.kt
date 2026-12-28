package neth.iecal.curbox.utils

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.api.CurboxApiCommands
import neth.iecal.curbox.api.CurboxApiContract
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.FocusStatsEntity
import neth.iecal.curbox.data.models.ManualFocusGroup
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.nfc.NfcFocusHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The entry points on this device (another app, an NFC tag and Curbox's own saves) must leave a
 * focus session that cannot be ended as it is, along with its statistics. The device clock runs
 * three hours ahead of enforcement time, as after a child moved it.
 */
class LockedFocusEntryPointsTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val dataStore = DataStoreManager(context)
    private val database = AppDatabase.getInstance(context)
    private val statsDao = database.focusStatsDao()
    private val nfcPrefs = context.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
    private lateinit var originalNfcPrefs: Map<String, *>
    private lateinit var original: Settings
    private var enforcementNow = 0L

    // No apps or websites, so a running accessibility service blocks nothing during the test.
    private val locked = ManualFocusGroup(groupId = LOCKED_ID, groupName = "Locked", exitable = false)
    private val other = ManualFocusGroup(groupId = OTHER_ID, groupName = "Other")

    @Before
    fun saveOriginalSettings() {
        original = runBlocking { store.data.first() }
        originalNfcPrefs = nfcPrefs.all.filterKeys { it in NFC_KEYS }
        deleteTestSessions()
        moveDeviceClockAhead()
    }

    private fun moveDeviceClockAhead() {
        enforcementNow = System.currentTimeMillis() - 3 * HOUR_MS
        var anchor: ClockAnchor? = null
        val clock = BootAnchoredClock({ enforcementNow }, { 0L }, { 1 }, object : ClockAnchorStore {
            override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
                decide(anchor)?.also { anchor = it }
        })
        clock.nowMs()
        EnforcementClock.installForTest(clock)
    }

    @After
    fun restoreOriginalSettings() {
        // Curbox.onCreate installed the real clock in this process.
        EnforcementClock.installForTest(null)
        EnforcementClock.init(context)
        runBlocking {
            store.updateData {
                it.copy(
                    manualFocusGroups = original.manualFocusGroups,
                    activeManualFocusGroupId = original.activeManualFocusGroupId
                )
            }
        }
        deleteTestSessions()
        // A tag start remembers its group and duration.
        nfcPrefs.edit().apply {
            NFC_KEYS.forEach { remove(it) }
            (originalNfcPrefs[NFC_KEYS[0]] as String?)?.let { putString(NFC_KEYS[0], it) }
            (originalNfcPrefs[NFC_KEYS[1]] as Int?)?.let { putInt(NFC_KEYS[1], it) }
        }.commit()
    }

    private fun deleteTestSessions() {
        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM focus_stats WHERE groupId IN (?, ?)",
            arrayOf<Any>(LOCKED_ID, OTHER_ID)
        )
    }

    /** Stores a running session of [group] with its statistics row and returns what is stored. */
    private suspend fun seed(
        group: ManualFocusGroup = locked,
        endsAt: Long = EnforcementClock.nowMs() + HOUR_MS
    ): Settings {
        store.updateData {
            it.copy(
                manualFocusGroups = listOf(group, other),
                activeManualFocusGroupId = Pair(group.groupId, endsAt)
            )
        }
        statsDao.insert(
            FocusStatsEntity(
                groupId = group.groupId,
                startTimeInMillis = System.currentTimeMillis() - 60_000L,
                estimatedEndTimeInMillis = endsAt,
                actualEndTimeInMillis = 0L,
                status = 0
            )
        )
        return store.data.first()
    }

    private fun testSessions(): List<Pair<String, Int>> =
        database.openHelper.writableDatabase
            .query(
                "SELECT groupId, status FROM focus_stats WHERE groupId IN (?, ?) ORDER BY groupId",
                arrayOf<Any>(LOCKED_ID, OTHER_ID)
            )
            .use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getInt(1))
                }
            }

    /** Start, estimated end and actual end of the one statistics row of [OTHER_ID]. */
    private fun recordedTimes(): Triple<Long, Long, Long> =
        database.openHelper.writableDatabase
            .query(
                "SELECT startTimeInMillis, estimatedEndTimeInMillis, actualEndTimeInMillis " +
                    "FROM focus_stats WHERE groupId = ?",
                arrayOf<Any>(OTHER_ID)
            )
            .use { cursor ->
                assertEquals(1, cursor.count)
                cursor.moveToFirst()
                Triple(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2))
            }

    private suspend fun allowOnlyTheOtherGroupWithNoSession() {
        store.updateData {
            it.copy(manualFocusGroups = listOf(other), activeManualFocusGroupId = Pair(null, 0L))
        }
    }

    @Test
    fun aSessionStartedAndStoppedByAnotherAppIsRecordedInEnforcementTime() = runBlocking {
        allowOnlyTheOtherGroupWithNoSession()

        assertTrue(startFromApi(OTHER_ID))
        assertEquals(Triple(enforcementNow, enforcementNow + 60_000L, 0L), recordedTimes())

        assertTrue(stopFromApi())
        assertEquals(Triple(enforcementNow, enforcementNow + 60_000L, enforcementNow), recordedTimes())
    }

    @Test
    fun aSessionStartedAndStoppedByATagIsRecordedInEnforcementTime() = runBlocking {
        allowOnlyTheOtherGroupWithNoSession()

        val start = NfcFocusHandler.handle(context, Uri.parse("curbox://focus/start?group=$OTHER_ID&mins=1"))
        assertEquals(NfcFocusHandler.Result.Started(other.groupName, 1), start)
        assertEquals(Triple(enforcementNow, enforcementNow + 60_000L, 0L), recordedTimes())

        val stop = NfcFocusHandler.handle(context, Uri.parse("curbox://focus/stop"))
        assertEquals(NfcFocusHandler.Result.Stopped, stop)
        assertEquals(Triple(enforcementNow, enforcementNow + 60_000L, enforcementNow), recordedTimes())
    }

    private suspend fun startFromApi(groupId: String): Boolean =
        CurboxApiCommands.runCommand(
            context,
            "START_FOCUS",
            Bundle().apply {
                putString(CurboxApiContract.ARG_TARGET, groupId)
                putInt(CurboxApiContract.ARG_MINUTES, 1)
            }
        )

    private suspend fun stopFromApi(): Boolean =
        CurboxApiCommands.runCommand(context, "STOP_FOCUS", Bundle())

    @Test
    fun anotherAppCannotStopALockedSession() = runBlocking {
        val before = seed()

        val applied = stopFromApi()

        assertFalse(applied)
        assertEquals(before.activeManualFocusGroupId, store.data.first().activeManualFocusGroupId)
        assertEquals(listOf(LOCKED_ID to RUNNING), testSessions())
    }

    @Test
    fun anotherAppCannotReplaceALockedSession() = runBlocking {
        val before = seed()

        val applied = startFromApi(OTHER_ID)

        assertFalse(applied)
        assertEquals(before.activeManualFocusGroupId, store.data.first().activeManualFocusGroupId)
        assertEquals(listOf(LOCKED_ID to RUNNING), testSessions())
    }

    @Test
    fun theStoreKeepsALockedSessionWhenAskedToStopOrStart() = runBlocking {
        val before = seed()

        dataStore.setManualFocusStateToInactive()
        dataStore.setManualFocusStateToActive(OTHER_ID, 60_000L)

        assertEquals(before.activeManualFocusGroupId, store.data.first().activeManualFocusGroupId)
    }

    @Test
    fun savingGroupsKeepsTheRunningLockedGroupAndSavesTheOthers() = runBlocking {
        seed()
        val renamed = other.copy(groupName = "Renamed")

        dataStore.updateManualFocusGroups(listOf(locked.copy(exitable = true), renamed))
        assertEquals(listOf(locked, renamed), store.data.first().manualFocusGroups)

        dataStore.updateManualFocusGroups(listOf(renamed))
        assertEquals(setOf(locked, renamed), store.data.first().manualFocusGroups.toSet())
    }

    @Test
    fun aTagCannotStopOrReplaceALockedSession() = runBlocking {
        val before = seed()

        val stop = NfcFocusHandler.handle(context, Uri.parse("curbox://focus/stop"))
        val start = NfcFocusHandler.handle(context, Uri.parse("curbox://focus/start?group=$OTHER_ID"))

        assertEquals(NfcFocusHandler.Result.NotExitable, stop)
        assertEquals(NfcFocusHandler.Result.NotExitable, start)
        assertEquals(before.activeManualFocusGroupId, store.data.first().activeManualFocusGroupId)
        assertEquals(listOf(LOCKED_ID to RUNNING), testSessions())
    }

    @Test
    fun anotherAppSeesALockedSessionAsRunning() = runBlocking {
        seed()

        val state = checkNotNull(CurboxApiCommands.queryState(context, "FOCUS_ACTIVE"))

        assertEquals("true", state["active"])
        assertEquals("60", state[CurboxApiContract.VAR_FOCUS_REMAINING])
    }

    @Test
    fun aSessionStartedThroughTheStoreEndsAfterItsDurationOfEnforcementTime() = runBlocking {
        store.updateData {
            it.copy(manualFocusGroups = listOf(other), activeManualFocusGroupId = Pair(null, 0L))
        }

        dataStore.setManualFocusStateToActive(OTHER_ID, 60_000L)

        assertEquals(
            OTHER_ID to enforcementNow + 60_000L,
            store.data.first().activeManualFocusGroupId
        )
    }

    @Test
    fun aSessionWhoseTimeIsOverStillEnds() = runBlocking {
        seed(endsAt = EnforcementClock.nowMs() - 1_000L)

        val applied = stopFromApi()

        assertTrue(applied)
        assertEquals(null, store.data.first().activeManualFocusGroupId.first)
        assertEquals(listOf(LOCKED_ID to COMPLETED), testSessions())
    }

    @Test
    fun aSessionThatCanBeEndedStillStops() = runBlocking {
        seed(locked.copy(exitable = true))

        val applied = stopFromApi()

        assertTrue(applied)
        assertEquals(null, store.data.first().activeManualFocusGroupId.first)
        assertEquals(listOf(LOCKED_ID to COMPLETED), testSessions())
    }

    @Test
    fun aSessionThatCanBeEndedCanStillBeReplaced() = runBlocking {
        seed(locked.copy(exitable = true))

        val applied = startFromApi(OTHER_ID)

        assertTrue(applied)
        assertEquals(OTHER_ID, store.data.first().activeManualFocusGroupId.first)
        assertEquals(listOf(LOCKED_ID to RUNNING, OTHER_ID to RUNNING), testSessions())
    }

    private companion object {
        const val LOCKED_ID = "test-locked-focus"
        const val OTHER_ID = "test-other-focus"
        const val RUNNING = 0
        const val COMPLETED = 1
        const val HOUR_MS = 60 * 60_000L
        val NFC_KEYS = listOf("lastFocusGroupId", "lastFocusDuration")
    }
}
