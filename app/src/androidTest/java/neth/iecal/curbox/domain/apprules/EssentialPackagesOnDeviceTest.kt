package neth.iecal.curbox.domain.apprules

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Reads the real package manager of the device and changes nothing. */
@RunWith(AndroidJUnit4::class)
class EssentialPackagesOnDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Android Settings has a fallback Home for the moment before the real one can start. */
    @Test
    fun rulesCanCoverAndroidSettings() {
        val settings = packageThatOpens(Intent(Settings.ACTION_SETTINGS))
        val home = packageThatOpens(home())
        assumeTrue("Settings answers the Home action on this device", settings in packagesThatAnswerHome())

        val essential = AppRulePackageScopeReader.fromContext(context).readEssentialPackages()

        assertFalse("$settings is left out of every rule", settings in essential)
        assertTrue("$home is the launcher", home in essential)
    }

    private fun home() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

    private fun packageThatOpens(intent: Intent): String =
        context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)!!
            .activityInfo.packageName

    private fun packagesThatAnswerHome(): Set<String> =
        context.packageManager.queryIntentActivities(home(), PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }.toSet()
}
