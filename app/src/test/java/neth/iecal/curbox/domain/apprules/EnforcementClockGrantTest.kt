package neth.iecal.curbox.domain.apprules

import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.ForegroundSession
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.utils.BootAnchoredClock
import neth.iecal.curbox.utils.ClockAnchor
import neth.iecal.curbox.utils.ClockAnchorStore
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.GuardianExtraTimeGrantWrite
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** 기기 시계가 하루 어긋나도 보호자 추가시간은 서비스의 사용일에 지급된다. */
class EnforcementClockGrantTest {

    @After
    fun restoreDeviceClock() {
        EnforcementClock.installForTest(null)
    }

    @Test
    fun grantBasisAndWriteFallOnTheServicesUseDayWhileTheDeviceClockIsOneDayAhead() = runBlocking {
        val bootedAt = LocalDateTime.of(2027, 8, 18, 10, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        var deviceWall = bootedAt
        var elapsed = 60_000L
        var anchor: ClockAnchor? = null
        val clock = BootAnchoredClock({ deviceWall }, { elapsed }, { 1 }, object : ClockAnchorStore {
            override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
                decide(anchor)?.also { anchor = it }
        })
        clock.nowMs()
        EnforcementClock.installForTest(clock)
        deviceWall += 24 * 60 * MINUTE
        elapsed += MINUTE

        val settings = Settings(
            appRuleSnapshot = AppRuleSnapshot(
                listOf(AppRuleAppGroup("group", "Group", listOf("example.target"))),
                listOf(AppRule(id = RULE, name = "r", appGroupId = "group", allowedMinutes = 30L))
            )
        )
        // The clock argument is left out: the default is what the guardian screens use.
        val query = AppRuleGuardianExtraTimeGrantQuery(
            effectiveSettings = MutableStateFlow(settings),
            sessionRepository = NoSessions,
            packageScopeReader = AppRulePackageScopeReader(
                launchableReader = { setOf("example.target") },
                essentialReader = { emptySet() }
            )
        )

        val basis = checkNotNull(query.currentBasis(RULE))
        assertEquals("2027-08-18", basis.useDayId)

        val grantedAt = EnforcementClock.nowMs()
        val written = GuardianExtraTimeGrantWrite.nextSettingsFromAuthenticatedSession(
            current = settings,
            basis = basis,
            durationMinutes = 5L,
            grantedAtMs = grantedAt,
            sessionAuthenticated = true,
            transactionNowMs = EnforcementClock.nowMs()
        )

        assertEquals(
            5 * MINUTE,
            AppRuleGuardianOverrides.grantMillisForRule(
                written.appRuleOverrideState, RULE, "2027-08-18", EnforcementClock.nowMs()
            )
        )
        assertEquals(
            GuardianExtraTimeGrantWrite.Result.Stored,
            GuardianExtraTimeGrantWrite.resultFor(written, basis, 5L, grantedAt, EnforcementClock.nowMs())
        )
    }

    private object NoSessions : CurrentUseDaySessionRepository {
        override suspend fun startSession(useDayId: String, packageName: String, startedAtMs: Long): Long =
            error("not used")
        override suspend fun finishSession(id: Long, endedAtMs: Long) {
            error("not used")
        }
        override suspend fun updateSessionEnd(id: Long, endedAtMs: Long) {
            error("not used")
        }
        override suspend fun sessionsForUseDay(useDayId: String): List<ForegroundSession> = emptyList()
        override suspend fun sessionsForUseDay(
            useDayId: String,
            generationStartedAtMs: Long
        ): List<ForegroundSession> = emptyList()
        override suspend fun finishOpenSessions(useDayId: String, endedAtMs: Long) {
            error("not used")
        }
    }

    private companion object {
        const val RULE = "rule"
        const val MINUTE = 60_000L
    }
}
