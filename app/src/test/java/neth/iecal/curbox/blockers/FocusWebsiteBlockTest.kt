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
        listOf("chrome://flags.page", "about:blank.page", "Type web address").forEach {
            assertFalse(it, focusModeBlocksWebsite(reddit, BLOCK_ALL_EXCEPT_SELECTED, it))
        }
    }

    @Test
    fun aGroupWithoutWebsitesBlocksNoSite() {
        val none = focusWebsitePatterns(emptyList())
        assertFalse(focusModeBlocksWebsite(none, BLOCK_SELECTED, "example.org"))
        assertFalse(focusModeBlocksWebsite(none, BLOCK_ALL_EXCEPT_SELECTED, "example.org"))
    }
}
