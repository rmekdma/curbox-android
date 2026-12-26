package neth.iecal.curbox.domain.apprules

import android.content.Intent

/**
 * The calls app rule enforcement makes on the accessibility service to act on the screen.
 * Every call happens on the main thread. An implementation may throw, and callers contain it.
 */
interface AppRuleEffects {
    /** Sends the user to the home screen. */
    fun pressHome()

    /**
     * Closes the picture in picture windows of [packageNames], which Home leaves playing. Returns
     * at once. An app or device that refuses keeps its window, and the cover over that window then
     * keeps the keyboard focus from the guardian screen.
     */
    fun closePictureInPicture(packageNames: Set<String>) {}

    /** Starts a separate screen, for example the guardian approval screen. */
    fun startActivity(intent: Intent)

    /**
     * Shows or removes the notice that app rules are off because the settings cannot be read.
     * Removing it also removes a notice that an earlier process left showing.
     */
    fun setRulesOffNotice(shown: Boolean) {}
}
