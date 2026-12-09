package neth.iecal.curbox.debug

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import neth.iecal.curbox.utils.AppLog
import neth.iecal.curbox.utils.DataStoreManager
import java.io.File

/**
 * Debug-only seam that lets device tests change Settings through the app's own DataStore.
 *
 * Why: copying settings.json behind DataStore's back leaves live processes on their cached value,
 * because the multi-process version counter only moves inside DataStore writes. One real
 * updateData makes every process re-read the file.
 *
 * Contract: reads and deletes `filesDir/test_settings_patch.json` (a JSON object of top-level
 * Settings fields), applies it with [TestSettingsPatch]. Result code is [Activity.RESULT_OK] on
 * success, [RESULT_REJECTED] otherwise with the reason as result data. The file name is fixed
 * so callers cannot point the receiver at other paths.
 */
class TestSettingsPatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val file = File(appContext.filesDir, PATCH_FILE_NAME)
                if (!file.isFile) throw TestSettingsPatchRejected("patch file missing")
                val patchJson = try {
                    file.readText()
                } finally {
                    file.delete()
                }
                val gson = Gson()
                DataStoreManager.getSettingsDataStore(appContext, gson).updateData { current ->
                    TestSettingsPatch.apply(gson, current, patchJson)
                }
                AppLog.i(TAG, "applied patch")
                pending.resultCode = Activity.RESULT_OK
            } catch (e: CancellationException) {
                throw e
            } catch (e: TestSettingsPatchRejected) {
                Log.e(TAG, "rejected: ${e.message}")
                pending.resultCode = RESULT_REJECTED
                pending.resultData = e.message
            } catch (e: Exception) {
                Log.e(TAG, "failed", e)
                pending.resultCode = RESULT_REJECTED
                pending.resultData = e.toString()
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION = "neth.iecal.curbox.debug.action.APPLY_TEST_SETTINGS_PATCH"
        const val PATCH_FILE_NAME = "test_settings_patch.json"
        const val RESULT_REJECTED = 1
        private const val TAG = "TestSettingsPatch"
    }
}
