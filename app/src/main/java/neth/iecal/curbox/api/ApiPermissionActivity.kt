package neth.iecal.curbox.api

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.R
import neth.iecal.curbox.utils.DataStoreManager
import java.io.IOException

/**
 * The Allow or Deny screen a client opens to ask the user for access, like the Shizuku permission
 * prompt. A binder cannot draw UI, so clients launch this with startActivityForResult and the
 * matching action. On allow we remember the requesting package in [ApiAuthStore]. While a
 * guardian password exists, allow only takes effect after that password is entered.
 */
class ApiPermissionActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val requester = requestingPackage()
        if (requester == null) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        lifecycleScope.launch {
            if (ApiAuthStore.isAnyGranted(this@ApiPermissionActivity, arrayOf(requester))) {
                setResult(Activity.RESULT_OK)
                finish()
            } else {
                askToAllow(requester)
            }
        }
    }

    private fun askToAllow(requester: String) {
        val appLabel = labelFor(requester)

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.api_permission_title))
            .setMessage(getString(R.string.api_permission_message, appLabel))
            .setCancelable(false)
            .setPositiveButton(R.string.api_permission_allow) { _, _ -> allowAfterGuardian(requester) }
            .setNegativeButton(R.string.api_permission_deny) { _, _ -> refuse() }
            .setOnCancelListener { refuse() }
            .show()
    }

    private fun allowAfterGuardian(requester: String) {
        lifecycleScope.launch {
            val passwordExists = try {
                DataStoreManager(applicationContext).guardianPasswordConfigured()
            } catch (e: IOException) {
                CrashLogger(applicationContext).logNonFatalError(e)
                refuse()
                return@launch
            }
            if (passwordExists) askGuardianPassword(requester) else allow(requester, false)
        }
    }

    private fun askGuardianPassword(requester: String) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.guardian_password_hint)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.guardian_enter_password)
            .setView(input)
            .setCancelable(false)
            .setPositiveButton(R.string.common_continue) { _, _ ->
                lifecycleScope.launch {
                    val valid = try {
                        DataStoreManager(applicationContext)
                            .guardianPasswordIsValid(input.text.toString())
                    } catch (e: IOException) {
                        CrashLogger(applicationContext).logNonFatalError(e)
                        refuse()
                        return@launch
                    }
                    if (valid) {
                        allow(requester, true)
                    } else {
                        Toast.makeText(
                            this@ApiPermissionActivity,
                            R.string.guardian_wrong_password,
                            Toast.LENGTH_LONG
                        ).show()
                        refuse()
                    }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> refuse() }
            .show()
    }

    private fun allow(requester: String, guardianConfirmed: Boolean) {
        // Allowing also turns the API on so the grant takes effect right away.
        ApiAuthStore.setApiEnabled(this, true)
        ApiAuthStore.grant(this, requester, guardianConfirmed)
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun refuse() {
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    /** callingPackage is reliable when launched for result; referrer is the fallback. */
    private fun requestingPackage(): String? = callingPackage ?: referrer?.host

    private fun labelFor(packageName: String): String {
        return try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            packageName
        }
    }
}
