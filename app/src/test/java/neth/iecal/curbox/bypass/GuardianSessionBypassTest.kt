package neth.iecal.curbox.bypass

import neth.iecal.curbox.utils.GuardianPassword
import neth.iecal.curbox.utils.GuardianSessionRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 결함이 있으면 실패한다. */
class GuardianSessionBypassTest {
    private val registry = GuardianSessionRegistry
    private val credential = GuardianPassword.createCredential("pwd", iterations = 1)

    @Before fun setUp() = registry.resetForTest()
    @After fun tearDown() = registry.resetForTest()

    private fun guardianOpensCurbox() {
        registry.onActivityStarted()
        registry.onCurboxActivityStarted()
        assertTrue(registry.session.authenticate("pwd", credential))
    }

    private fun curboxLeavesTheScreen() {
        registry.onActivityStopped()
        registry.onCurboxActivityStopped()
    }

    @Test
    fun control_leavingNormallyLocksCurbox() {
        guardianOpensCurbox()
        curboxLeavesTheScreen()
        registry.onActivityStarted()
        registry.onCurboxActivityStarted()
        assertFalse(registry.session.isAuthenticated(hasPassword = true))
    }

    /** 보호자가 파일 선택 화면을 띄우고 Home을 누른 뒤, widget(CLEAR_TASK)으로 다시 연다. */
    @Test
    fun abandoningAFilePickerLocksCurbox() {
        guardianOpensCurbox()
        registry.markOneShotSystemResult()
        curboxLeavesTheScreen()
        registry.onActivityStarted()
        registry.onCurboxActivityStarted()
        assertFalse("비밀번호 없이 열렸다", registry.session.isAuthenticated(hasPassword = true))
    }

    /** 아이가 QR scan을 버려 둔 뒤, 보호자가 평소처럼 인증하고 나간다. */
    @Test
    fun anAbandonedQrScanDoesNotKeepALaterGuardianSessionOpen() {
        registry.onActivityStarted()
        registry.markOneShotSystemResult()
        registry.onActivityStopped()

        guardianOpensCurbox()
        curboxLeavesTheScreen()
        registry.onActivityStarted()
        registry.onCurboxActivityStarted()
        assertFalse("비밀번호 없이 열렸다", registry.session.isAuthenticated(hasPassword = true))
    }
}
