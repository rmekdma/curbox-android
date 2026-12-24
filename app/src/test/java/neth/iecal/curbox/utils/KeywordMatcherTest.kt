package neth.iecal.curbox.utils

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which addresses a user's blocked keyword catches, and which it leaves alone. */
class KeywordMatcherTest {

    private fun assertMatches(keyword: String, blocked: List<String>, allowed: List<String>) {
        val patterns = KeywordMatcher.compileKeywords(listOf(keyword))
        val addresses = blocked + allowed
        assertEquals(
            "addresses caught by '$keyword'",
            blocked,
            addresses.filter { KeywordMatcher.matchesPatterns(patterns, it) }
        )
    }

    @Test
    fun aDomainCatchesItsPagesButNotALookalikeDomain() = assertMatches(
        "YouTube.com",
        blocked = listOf("youtube.com", "youtube.com/shorts", "youtube.com?v=1", "https://www.youtube.com/"),
        allowed = listOf("notyoutube.com", "youtube.com.evil.net", "youtube.community")
    )

    @Test
    fun aTypedFullAddressCatchesTheShortForm() = assertMatches(
        " https://www.x.com/ ",
        blocked = listOf("x.com", "x.com/home"),
        allowed = listOf("example.com/x.com")
    )

    @Test
    fun aPlainWordCatchesADomainLabelButNotPartOfOne() = assertMatches(
        "youtube",
        blocked = listOf("youtube.com", "m.youtube.com/watch"),
        allowed = listOf("youtubekids.com", "example.com/youtube")
    )

    @Test
    fun aPathCatchesThatPathOnAnySiteButNotALongerName() = assertMatches(
        "/shorts",
        blocked = listOf("youtube.com/shorts", "youtube.com/shorts/abc", "other.net/shorts?a=1"),
        allowed = listOf("youtube.com", "youtube.com/shortsfoo", "youtube.com/a/shorts", "shorts.com")
    )

    @Test
    fun aLeadingStarDotCatchesTheDomainAndItsSubdomainsOnly() = assertMatches(
        "*.example.com",
        blocked = listOf("example.com", "a.example.com/page", "a.b.example.com"),
        allowed = listOf("notexample.com", "example.com.evil.net", "site.net/example.com")
    )

    @Test
    fun aQuestionMarkStandsForExactlyOneCharacter() = assertMatches(
        "site?.com",
        blocked = listOf("site1.com", "siteA.com/page"),
        allowed = listOf("site.com", "site12.com")
    )

    @Test
    fun aRegexKeywordCatchesWhatItDescribes() = assertMatches(
        "r:(?:shorts|reels)",
        blocked = listOf("youtube.com/Shorts", "instagram.com/reels/1"),
        allowed = listOf("youtube.com/watch")
    )

    @Test
    fun aBrokenOrBlankEntryCatchesNothingAndKeepsTheOtherEntriesWorking() {
        val patterns = KeywordMatcher.compileKeywords(listOf("r:(", "   ", "reddit.com"))

        assertEquals(
            listOf("reddit.com/r/all"),
            listOf("example.com", "reddit.com/r/all").filter { KeywordMatcher.matchesPatterns(patterns, it) }
        )
    }
}
