package neth.iecal.curbox.blockers

import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.utils.KeywordMatcher
import java.util.Locale

/** The compiled website list of a focus group, or null when the group lists none. */
internal fun focusWebsitePatterns(keywords: Collection<String>): Pair<List<Regex>, List<String>>? =
    // Decided by the raw list: an allow list whose entries compile to nothing still allows no site.
    if (keywords.isEmpty()) null else KeywordMatcher.compileKeywords(keywords)

/**
 * True when focus mode must leave the page at [urlIdentifier]. The allow list mode never blocks
 * the browser's own pages, such as a new tab.
 */
internal fun focusModeBlocksWebsite(
    patterns: Pair<List<Regex>, List<String>>?,
    blockMode: FocusBlockMode,
    urlIdentifier: String
): Boolean {
    if (patterns == null || urlIdentifier.isEmpty()) return false
    if (blockMode == FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED && isInternalBrowserPage(urlIdentifier)) return false

    val matched = KeywordMatcher.matchesPatterns(patterns, urlIdentifier)
    return if (blockMode == FocusBlockMode.BLOCK_SELECTED) matched else !matched
}

private fun isInternalBrowserPage(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return lower.startsWith("chrome://") || lower.startsWith("about:") ||
           lower.contains("newtab") || lower.contains("bookmarks") ||
           lower.contains("history") || lower.startsWith("search") ||
           lower.endsWith("url") || lower.contains("Search Google or type URL") ||
           !lower.contains('.') || lower.contains("null")
}
