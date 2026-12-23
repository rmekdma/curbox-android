package neth.iecal.curbox.api

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withHint
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.R
import neth.iecal.curbox.data.models.GuardianAuthConfig
import neth.iecal.curbox.testing.AwakeScreenRule
import neth.iecal.curbox.utils.DataStoreManager
import neth.iecal.curbox.utils.GuardianPassword
import org.hamcrest.Matcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * While a guardian password exists, another app may only control Curbox after the guardian
 * confirmed it with that password.
 *
 * The permission screen takes the requester from the launch referrer here, and the service sees
 * this process as its caller, so the test's own package stands in for a client app.
 */
@RunWith(AndroidJUnit4::class)
class ApiGuardianPasswordTest {

    @get:Rule
    val awakeScreen = AwakeScreenRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DataStoreManager.getSettingsDataStore(context, Gson())
    private val client = context.packageName
    private lateinit var originalPassword: GuardianAuthConfig
    private var originalApiEnabled = false

    // A known password, so a killed run does not leave the device locked with an unknown one.
    private val password = "curbox-test"

    private lateinit var api: ICurboxApi
    private val connected = CountDownLatch(1)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            api = ICurboxApi.Stub.asInterface(service)
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }

    @Before
    fun setUp() {
        originalPassword = runBlocking { store.data.first() }.guardianAuthConfig
        originalApiEnabled = ApiAuthStore.isApiEnabled(context)
        ApiAuthStore.revoke(context, client)
        ApiAuthStore.setApiEnabled(context, false)
        context.bindService(
            Intent(context, CurboxApiService::class.java),
            connection,
            android.content.Context.BIND_AUTO_CREATE
        )
        assertTrue("the API service did not connect", connected.await(5, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        context.unbindService(connection)
        ApiAuthStore.revoke(context, client)
        ApiAuthStore.setApiEnabled(context, originalApiEnabled)
        runBlocking { store.updateData { it.copy(guardianAuthConfig = originalPassword) } }
    }

    @Test
    fun anOldGrantStopsWorkingWhileAPasswordExists() {
        allowWithoutGuardianCheck()
        setGuardianPassword(password)

        assertFalse(api.isGranted)
        assertEquals(CurboxApiContract.STATUS_DENIED, api.execute("NOT_A_COMMAND", Bundle()))
        assertNull(api.list("STATUS"))
    }

    @Test
    fun askingAgainWithAnOldGrantShowsThePermissionWindow() {
        allowWithoutGuardianCheck()
        setGuardianPassword(password)

        askForPermission().use {
            awaitInDialog(withText(R.string.api_permission_allow))
        }
    }

    @Test
    fun theRightPasswordAllowsTheApp() {
        setGuardianPassword(password)

        askForPermission().use { screen ->
            tapAllow()
            enterPassword(screen, password)
        }

        assertTrue(ApiAuthStore.isApiEnabled(context))
        assertTrue(api.isGranted)
    }

    @Test
    fun aWrongPasswordSavesNothing() {
        setGuardianPassword(password)

        askForPermission().use { screen ->
            tapAllow()
            enterPassword(screen, "not-$password")
        }

        assertNothingSaved()
    }

    @Test
    fun cancellingThePasswordSavesNothing() {
        setGuardianPassword(password)

        askForPermission().use { screen ->
            tapAllow()
            awaitInDialog(withHint(R.string.guardian_password_hint))
            performInDialog(withText(R.string.cancel), click())
            awaitClosed(screen)
        }

        assertNothingSaved()
    }

    @Test
    fun anAppAllowedAgainWithoutAPasswordIsNotConfirmed() {
        setGuardianPassword(password)
        askForPermission().use { screen ->
            tapAllow()
            enterPassword(screen, password)
        }

        setGuardianPassword("")
        ApiAuthStore.revoke(context, client)
        allowWithoutGuardianCheck()
        setGuardianPassword(password)

        assertFalse(api.isGranted)
    }

    @Test
    fun withoutAPasswordAllowSavesAtOnce() {
        setGuardianPassword("")

        askForPermission().use { screen ->
            performInDialog(withText(R.string.api_permission_allow), click())
            awaitClosed(screen)
        }

        assertTrue(ApiAuthStore.isApiEnabled(context))
        assertTrue(api.isGranted)
    }

    @Test
    fun withoutAPasswordAnAllowedAppIsNotAskedAgain() {
        setGuardianPassword("")
        allowWithoutGuardianCheck()

        askForPermission().use { screen -> awaitClosed(screen) }

        assertTrue(api.isGranted)
    }

    /** The grant an app holds if it was allowed before any guardian password existed. */
    private fun allowWithoutGuardianCheck() {
        ApiAuthStore.setApiEnabled(context, true)
        ApiAuthStore.grant(context, client)
    }

    private fun setGuardianPassword(value: String) {
        val credential = if (value.isEmpty()) {
            GuardianAuthConfig()
        } else {
            GuardianPassword.createCredential(value)
        }
        runBlocking { store.updateData { it.copy(guardianAuthConfig = credential) } }
    }

    private fun askForPermission(): ActivityScenario<ApiPermissionActivity> =
        ActivityScenario.launch(
            Intent(context, ApiPermissionActivity::class.java)
                .putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://$client"))
        )

    /** Taps Allow and checks that a password is still needed before anything is saved. */
    private fun tapAllow() {
        awaitInDialog(withText(R.string.api_permission_allow))
        performInDialog(withText(R.string.api_permission_allow), click())
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertNothingSaved()
    }

    private fun enterPassword(screen: ActivityScenario<ApiPermissionActivity>, value: String) {
        awaitInDialog(withHint(R.string.guardian_password_hint))
        performInDialog(withHint(R.string.guardian_password_hint), replaceText(value))
        performInDialog(withText(R.string.common_continue), click())
        awaitClosed(screen)
    }

    private fun assertNothingSaved() {
        assertFalse(client in ApiAuthStore.grantedPackages(context))
        assertFalse(ApiAuthStore.isApiEnabled(context))
    }

    private fun performInDialog(view: Matcher<View>, action: ViewAction) {
        onView(view).inRoot(isDialog()).perform(action)
    }

    /** The dialogs open after a settings read, which Espresso does not wait for. */
    private fun awaitInDialog(view: Matcher<View>) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (true) {
            try {
                onView(view).inRoot(isDialog()).check(matches(isDisplayed()))
                return
            } catch (error: Throwable) {
                if (SystemClock.elapsedRealtime() >= deadline) throw error
                SystemClock.sleep(50L)
            }
        }
    }

    private fun awaitClosed(screen: ActivityScenario<ApiPermissionActivity>) {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (screen.state != Lifecycle.State.DESTROYED) {
            assertTrue("the permission screen did not close", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50L)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
