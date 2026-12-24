package neth.iecal.curbox.api

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import neth.iecal.curbox.utils.DataStoreManager
import java.io.IOException

/**
 * Stores the Curbox API state: whether the API is on at all, and which apps the user has allowed.
 *
 * Identity is the calling app's package, so the user can see exactly who has access and revoke any
 * of them, the same way the Shizuku manager lists its allowed apps. Kept in the shared
 * "AppPreferences" file the rest of the app already uses.
 *
 * A grant made with the guardian password is also marked as confirmed. While a password exists,
 * only confirmed grants count, so grants from before the password do not get past the guardian.
 */
object ApiAuthStore {
    private const val PREFS = "AppPreferences"
    private const val KEY_ENABLED = "apiEnabled"
    private const val KEY_GRANTS = "apiAuthorizedPackages"
    private const val KEY_CONFIRMED = "apiGuardianConfirmedPackages"

    private val gson = Gson()
    private val mapType = object : TypeToken<MutableMap<String, Long>>() {}.type

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isApiEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setApiEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** Package -> time it was allowed, in millis. */
    fun grants(context: Context): Map<String, Long> {
        val raw = prefs(context).getString(KEY_GRANTS, null) ?: return emptyMap()
        return try {
            gson.fromJson(raw, mapType) ?: emptyMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun grantedPackages(context: Context): Set<String> = grants(context).keys

    /**
     * Whether one of these packages may use the API right now: the API is on and the package has
     * been granted. While a guardian password exists, that grant must also be confirmed. False
     * when the settings cannot be read, since that must never count as "no guardian".
     */
    suspend fun isAnyGranted(context: Context, packageNames: Array<String>?): Boolean {
        if (packageNames == null || !isApiEnabled(context)) return false
        val granted = grants(context).keys
        val allowed = packageNames.filter { it in granted }
        if (allowed.isEmpty()) return false
        val passwordExists = try {
            DataStoreManager(context.applicationContext).guardianPasswordConfigured()
        } catch (e: IOException) {
            Log.e("ApiAuthStore", "cannot read the guardian password state", e)
            return false
        }
        if (!passwordExists) return true
        val confirmed = confirmedPackages(context)
        return allowed.any { it in confirmed }
    }

    /** Pass [guardianConfirmed] only after the guardian password was checked for this grant. */
    fun grant(context: Context, packageName: String, guardianConfirmed: Boolean = false) {
        val updated = grants(context).toMutableMap()
        updated[packageName] = System.currentTimeMillis()
        save(context, updated)
        setConfirmed(context, packageName, guardianConfirmed)
    }

    fun revoke(context: Context, packageName: String) {
        val updated = grants(context).toMutableMap()
        updated.remove(packageName)
        save(context, updated)
        setConfirmed(context, packageName, false)
    }

    private fun confirmedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_CONFIRMED, null).orEmpty()

    private fun setConfirmed(context: Context, packageName: String, confirmed: Boolean) {
        val current = confirmedPackages(context)
        val updated = if (confirmed) current + packageName else current - packageName
        prefs(context).edit().putStringSet(KEY_CONFIRMED, updated).apply()
    }

    private fun save(context: Context, map: Map<String, Long>) {
        prefs(context).edit().putString(KEY_GRANTS, gson.toJson(map)).apply()
    }
}
