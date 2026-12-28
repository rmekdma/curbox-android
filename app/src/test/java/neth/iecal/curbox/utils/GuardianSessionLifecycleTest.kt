package neth.iecal.curbox.utils

import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.GuardianExtraTimeGrantBasis
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GuardianSessionLifecycleTest {

    @Before
    fun setUp() {
        GuardianSessionRegistry.resetForTest()
    }

    @After
    fun restoreDeviceClock() {
        EnforcementClock.installForTest(null)
        // 시작한 화면 수가 남으면 다음 class의 focus 판정이 달라진다.
        GuardianSessionRegistry.resetForTest()
    }

    // 기기 시계는 멈춰 있고 부팅 뒤 흐른 시간만 간다. 시계를 뒤로 옮겨 만료를 미루는 경우다.
    @Test
    fun navigationTokenExpiresByEnforcementTimeWhileTheDeviceClockStandsStill() {
        var elapsed = 60_000L
        var anchor: ClockAnchor? = null
        EnforcementClock.installForTest(
            BootAnchoredClock(
                { BootAnchoredClock.MIN_TRUSTED_WALL_MS }, { elapsed }, { 1 },
                object : ClockAnchorStore {
                    override fun update(decide: (ClockAnchor?) -> ClockAnchor?): ClockAnchor? =
                        decide(anchor)?.also { anchor = it }
                }
            )
        )
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)

        val fresh = GuardianSessionRegistry.issueInternalNavigationToken()
        elapsed += 9_000L
        assertTrue(GuardianSessionRegistry.consumeInternalNavigationToken(fresh))
        assertTrue(session.isAuthenticated(hasPassword = true))

        val stale = GuardianSessionRegistry.issueInternalNavigationToken()
        elapsed += 11_000L
        assertFalse(GuardianSessionRegistry.consumeInternalNavigationToken(stale))
        assertFalse(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun sessionRemainsAuthenticatedDuringInternalNavigationBetweenActivities() {
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))
        assertTrue(session.isAuthenticated(hasPassword = true))

        // Activity A starts
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        assertTrue(session.isAuthenticated(hasPassword = true))

        // Activity B starts (internal navigation: e.g. SelectAppsActivity opened)
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        // Activity A stops
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)

        // Session must remain authenticated
        assertTrue(session.isAuthenticated(hasPassword = true))

        // Activity B finishes and stops, Activity A resumes and starts
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)

        assertTrue(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun abandoningAnExternalScreenEndsTheSessionForTheNextLaunch() {
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)

        // A file picker opens over Curbox and is never finished.
        GuardianSessionRegistry.markExternalSystemScreen()
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)
        GuardianSessionRegistry.onCurboxActivityStopped()

        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        GuardianSessionRegistry.onCurboxActivityStarted()
        assertFalse(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun leavingAScanScreenEndsTheSessionWhileItsNavigationTokenIsStillPending() {
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)

        // The host opens the scanner, which covers it. The scanner never consumes the token.
        GuardianSessionRegistry.issueInternalNavigationToken()
        GuardianSessionRegistry.markExternalSystemScreen()
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)
        GuardianSessionRegistry.onCurboxActivityStopped()
        assertTrue(session.isAuthenticated(hasPassword = true))

        // Home is pressed on the scanner.
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)
        assertFalse(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun sessionIsInvalidatedImmediatelyWhenCurboxTransitionsToBackground() {
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))

        // Activity A started
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        assertTrue(session.isAuthenticated(hasPassword = true))

        // User presses Home or switches to another app (Activity A stops, count reaches 0)
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)

        // Session must be invalidated immediately!
        assertFalse(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun externalAppActivityDoesNotPreventSessionInvalidationOnBackgrounding() {
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))

        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        // External non-curbox activity starts/stops shouldn't increment curbox foreground count
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = false)
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)

        assertFalse(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun openingCurboxFromLauncherAfterBackgroundingRequiresPassword() {
        val session = GuardianSessionRegistry.session
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))

        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)

        // Backgrounded -> unauthenticated
        assertFalse(session.isAuthenticated(hasPassword = true))

        // Reopened from launcher
        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        assertFalse(session.isAuthenticated(hasPassword = true))

        // Authenticate again
        assertTrue(session.authenticate("pwd", GuardianPassword.createCredential("pwd", iterations = 1)))
        assertTrue(session.isAuthenticated(hasPassword = true))
    }

    @Test
    fun mainAppGrantAuthorizationFollowsManagementSessionAfterBackgrounding() {
        val session = GuardianSessionRegistry.session
        val credential = GuardianPassword.createCredential("pwd", iterations = 1)
        assertTrue(session.authenticate("pwd", credential))

        val current = Settings(
            guardianAuthConfig = credential,
            appRuleSnapshot = AppRuleSnapshot(appRules = listOf(AppRule(id = "rule")))
        )
        val basis = GuardianExtraTimeGrantBasis.capture(current, "rule", 1_000L)!!

        GuardianSessionRegistry.onActivityStarted(isCurboxActivity = true)
        assertTrue(session.isAuthenticated(hasPassword = true))
        val authorized = GuardianExtraTimeGrantWrite.nextSettingsFromAuthenticatedSession(
            current = current,
            basis = basis,
            durationMinutes = 10L,
            grantedAtMs = 1_001L,
            sessionAuthenticated = session.isAuthenticated(hasPassword = true)
        )
        assertNotEquals(current, authorized)

        GuardianSessionRegistry.onActivityStopped(isCurboxActivity = true)
        assertFalse(session.isAuthenticated(hasPassword = true))
        val denied = GuardianExtraTimeGrantWrite.nextSettingsFromAuthenticatedSession(
            current = current,
            basis = basis,
            durationMinutes = 10L,
            grantedAtMs = 1_002L,
            sessionAuthenticated = session.isAuthenticated(hasPassword = true)
        )
        assertEquals(current, denied)
    }
}

