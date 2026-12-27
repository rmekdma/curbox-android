package neth.iecal.curbox

import android.app.Application
import android.content.Context
import android.os.Build
import com.google.android.material.color.DynamicColors
import neth.iecal.curbox.data.sync.SyncGateway
import neth.iecal.curbox.plugins.PluginRuntime
import neth.iecal.curbox.services.FeatureFailures
import neth.iecal.curbox.utils.EnforcementClock
import neth.iecal.curbox.utils.GuardianSessionRegistry

class Curbox: Application() {
  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(base)
    PluginRuntime.installHostAccess()
  }

  override fun onCreate() {
    DynamicColors.applyToActivitiesIfAvailable(this)
    Thread.setDefaultUncaughtExceptionHandler(CrashLogger(this))
    super.onCreate()
    // Every process, before anything reads the settings or the rules.
    EnforcementClock.init(this)
    if (isMainProcess()) {
      GuardianSessionRegistry.initLifecycleCallbacks(this)
      // Before sync starts, so a failure it contains reaches the crash log and not only logcat.
      FeatureFailures.install(CrashLogger(this)::logNonFatalError)
      try {
        SyncGateway.init(this)
        if (SyncGateway.provider.isAvailable) SyncGateway.provider.start()
      } catch (e: Exception) {
        e.printStackTrace()
      }
      neth.iecal.curbox.utils.UsageStatsCleaner.cleanNowIfDue(this)
      neth.iecal.curbox.utils.SettingsChangeDelayUtils.applyDuePendingChangesAsync(this)
    }
  }

  private fun isMainProcess(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      return getProcessName() == packageName
    }
    val procName = run {
      try {
        java.io.File("/proc/self/cmdline").readText().trim { it <= ' ' || it == ' ' }
      } catch (e: Exception) {
        packageName
      }
    }
    return procName == packageName
  }
}

