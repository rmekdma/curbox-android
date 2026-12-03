package neth.iecal.curbox.domain.apprules

import android.content.Intent

/**
 * The calls app rule enforcement makes on the accessibility service to act on the screen.
 * Every call happens on the main thread. An implementation may throw, and callers contain it.
 */
interface AppRuleEffects {
    /** Sends the user to the home screen. */
    fun pressHome()

    /** Starts a separate screen, for example the guardian approval screen. */
    fun startActivity(intent: Intent)
}
