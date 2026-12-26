package neth.iecal.curbox.blockers

import neth.iecal.curbox.data.models.FocusBlockMode.BLOCK_ALL_EXCEPT_SELECTED
import neth.iecal.curbox.data.models.FocusBlockMode.BLOCK_SELECTED
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusWebsiteBlockTest {
    private val reddit = focusWebsitePatterns(listOf("reddit.com"))

    @Test
    fun selectedModeBlocksOnlyAListedSite() {
        assertTrue(focusModeBlocksWebsite(reddit, BLOCK_SELECTED, "reddit.com/r/all"))
        assertFalse(focusModeBlocksWebsite(reddit, BLOCK_SELECTED, "example.org/r/all"))
    }

    @Test
    fun allowListModeBlocksEverySiteThatIsNotListed() {
        assertTrue(focusModeBlocksWebsite(reddit, BLOCK_ALL_EXCEPT_SELECTED, "example.org"))
        assertFalse(focusModeBlocksWebsite(reddit, BLOCK_ALL_EXCEPT_SELECTED, "reddit.com/r/all"))
    }

    @Test
    fun allowListModeLeavesTheBrowsersOwnPagesAlone() {
        listOf(
            "chrome://flags.page",
            "about:blank.page",
            "Type web address",
            // What Chrome's address bar said on a new tab, chrome://history and chrome://version.
            "Search Google or type URL",
            "Search Google or type URL. Connection is not secure",
            "chrome://version. Connection is not secure",
            "Google 검색 또는 URL 입력. 연결이 안전하지 않음"
        ).forEach {
            assertFalse(it, focusModeBlocksWebsite(reddit, BLOCK_ALL_EXCEPT_SELECTED, it))
        }
    }

    @Test
    fun allowListModeBlocksASiteWhoseAddressOnlyLooksLikeABrowserPage() {
        listOf(
            "history.example.com",
            "search.example.com",
            "example.org/bookmarks",
            "example.org/newtab",
            "nullsite.example",
            "example.org/curl",
            // java.net.URI finds no host in these, so the tracker passes the bar's text as it is.
            "한글.kr. Connection is not secure",
            "http://my_site.example/page"
        ).forEach {
            assertTrue(it, focusModeBlocksWebsite(reddit, BLOCK_ALL_EXCEPT_SELECTED, it))
        }
    }

    @Test
    fun aGroupWithoutWebsitesBlocksNoSite() {
        val none = focusWebsitePatterns(emptyList())
        assertFalse(focusModeBlocksWebsite(none, BLOCK_SELECTED, "example.org"))
        assertFalse(focusModeBlocksWebsite(none, BLOCK_ALL_EXCEPT_SELECTED, "example.org"))
    }
}
