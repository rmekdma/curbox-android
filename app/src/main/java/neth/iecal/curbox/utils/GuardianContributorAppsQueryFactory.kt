package neth.iecal.curbox.utils

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import neth.iecal.curbox.CrashLogger
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.RoomCurrentUseDaySessionRepository
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.GuardianContributorAppsQuery

/** What the guardian screen needs to show and open one contributor app. */
data class GuardianContributorApp(
    val launchIntent: Intent,
    val label: CharSequence,
    val icon: Drawable
)

/** Composes the contributor apps query from the device's settings and installed apps. */
object GuardianContributorAppsQueryFactory {
    /** [appLookup] replaces the installed app lookup; the screen passes one only in debug tests. */
    fun create(
        context: Context,
        dataStore: DataStoreManager,
        appLookup: ((String) -> GuardianContributorApp?)? = null
    ): GuardianContributorAppsQuery<GuardianContributorApp> {
        val appContext = context.applicationContext
        val database = AppDatabase.getInstance(appContext)
        return GuardianContributorAppsQuery(
            effectiveSettings = dataStore.settings,
            sessionRepository = RoomCurrentUseDaySessionRepository(
                database.foregroundSessionDao()
            ),
            packageScopeReader = AppRulePackageScopeReader.fromContext(appContext),
            appLookup = appLookup ?: { packageName -> installedApp(appContext, packageName) }
        )
    }

    private fun installedApp(context: Context, packageName: String): GuardianContributorApp? = try {
        val packageManager = context.packageManager
        packageManager.getLaunchIntentForPackage(packageName)?.let { launchIntent ->
            val info = packageManager.getApplicationInfo(packageName, 0)
            GuardianContributorApp(
                launchIntent = launchIntent,
                label = info.loadLabel(packageManager),
                icon = info.loadIcon(packageManager)
            )
        }
    } catch (_: PackageManager.NameNotFoundException) {
        // Removed between the two reads, which is the same as not installed.
        null
    } catch (error: Exception) {
        CrashLogger(context).logNonFatalError(error)
        null
    }
}
