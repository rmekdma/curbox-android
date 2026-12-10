package neth.iecal.curbox.testing

import android.content.Context
import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner

/**
 * Starts every instrumented test with the terms already accepted, so the main screen opens
 * without the terms dialog whether or not the app data was cleared before the run.
 *
 * A test that covers the terms dialog itself must remove `hasAcceptedTerms` from
 * `AppPreferences` before it launches the main screen.
 */
class CurboxTestRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle?) {
        // commit, not apply: the first test may open the main screen right after this returns.
        targetContext.getSharedPreferences("AppPreferences", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("hasAcceptedTerms", true)
            .commit()
        super.onCreate(arguments)
    }
}
