package neth.iecal.curbox.blockers

import neth.iecal.curbox.data.models.FocusBlockMode
import neth.iecal.curbox.utils.KeywordMatcher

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

/**
 * The bar's text starts with an address when its first word has a dot inside. The browser can add
 * a note after the address. Anything else is the bar's own text, such as its hint, in any language.
 */
private fun isInternalBrowserPage(url: String): Boolean {
    val firstWord = url.trim().split(WHITESPACE, limit = 2).first().trimEnd('.')
    return '.' !in firstWord || BROWSER_PAGE_SCHEME.containsMatchIn(firstWord)
}

private val WHITESPACE = Regex("\\s+")

/** chrome://, brave://, about: and the like. Only the start counts: a site can carry an address in its query. */
private val BROWSER_PAGE_SCHEME = Regex("^(?!https?://)(?:[a-z][a-z0-9+.-]*://|about:)", RegexOption.IGNORE_CASE)
