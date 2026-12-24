package neth.iecal.curbox.utils

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

/**
 * The English text a user reads has no hyphens, en dashes or em dashes. Translations are not
 * checked, because other languages need them.
 */
class UserFacingCopyTest {

    /** Text from before this check. Take a name out when its text is rewritten. Do not add one. */
    private val hyphenBefore = setOf(
        "blocked_keyword_word_was_found",
        "curbox_extension_repo",
        "curbox_github_repo",
        "disable_shortform_video_feeds",
        "dont_fix_your_screen_time_alone",
        "fdroid_installation",
        "if_you_installed_from_an_apk",
        "installed_via_fdroid_appnyoure_all_set",
        "label_empty_dash",
        "let_me_quit_midsessions",
        "onboarding_non_session_title",
        "onboarding_restricted_settings_desc",
        "picker_dialog_advanced_desc",
        "picker_dialog_rule_desc",
        "put_in_messages_and_counters_floating",
        "reel_counter",
        "reels_blocker",
        "track_the_number_of_reels_consumed",
        "use_a_predefined_limit_like_5",
        "warning_invalid_qr",
        "your_digital_wellbeing",
    )

    @Test
    fun englishTextHasNoDashes() {
        val found = listOf("src/main/res/values/strings.xml", "../todo-plugin/src/main/res/values/strings.xml")
            .flatMap { textsIn(File(it)) }
            .filter { (_, text) -> text.any { it in "-\u2013\u2014" } }
            .map { (name, _) -> name }
            .toSet()

        assertEquals(
            "Rewrite these texts without a dash, for example as two short sentences",
            emptySet<String>(),
            found - hyphenBefore,
        )
        assertEquals("These no longer have a dash. Take them out of the list", emptySet<String>(), hyphenBefore - found)
    }

    /** Each string, plural form and array item, under the name of the resource that holds it. */
    private fun textsIn(file: File): List<Pair<String, String>> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        return (0 until root.childNodes.length)
            .mapNotNull { root.childNodes.item(it) as? Element }
            .flatMap { resource ->
                val items = resource.getElementsByTagName("item")
                val texts = (0 until items.length).map { items.item(it).textContent }
                    .ifEmpty { listOf(resource.textContent) }
                texts.map { resource.getAttribute("name") to it }
            }
    }
}
