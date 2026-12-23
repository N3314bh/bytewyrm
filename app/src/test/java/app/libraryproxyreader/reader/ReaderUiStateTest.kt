package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderUiStateTest {

    private val proxyOneOrigin = "https://learning-oreilly-com.ezproxy.example.org:4443"
    private val proxyTwoOrigin = "https://learning-oreilly-com.proxy2.example.org"
    private val isbn = "9781394211418"

    @Test
    fun `canonicalChapterKey matches across proxy origin, slug, query, and fragment`() {
        val proxyOneUrl = "$proxyOneOrigin/library/view/comptia-security-study/$isbn/c13.xhtml?foo=bar#sec1"
        val proxyTwoUrl = "$proxyTwoOrigin/library/view/-/$isbn/c13.xhtml"
        val directUrl = "https://learning.oreilly.com/library/view/comptia-security/$isbn/c13.xhtml#top"

        val expected = "$isbn|c13.xhtml"
        assertEquals(expected, ReaderSessionController.canonicalChapterKey(proxyOneUrl))
        assertEquals(expected, ReaderSessionController.canonicalChapterKey(proxyTwoUrl))
        assertEquals(expected, ReaderSessionController.canonicalChapterKey(directUrl))
    }

    @Test
    fun `ChapterCache hits across proxy origins and slugs`() {
        val cache = ChapterCache()
        val storedUrl = "$proxyOneOrigin/library/view/comptia-security-study/$isbn/c13.xhtml"
        cache[storedUrl] = CachedChapter(storedUrl, "Ch 13", "<p>Hello</p>", "", "")

        val lookupUrl = "$proxyTwoOrigin/library/view/-/$isbn/c13.xhtml#section-2"
        assertTrue(cache.containsKey(lookupUrl))
        assertNotNull(cache[lookupUrl])
        assertEquals("Ch 13", cache[lookupUrl]?.title)
    }

    @Test
    fun `deriveNavState resolves TOC highlight and adjacent links across slugs and origins`() {
        val toc = listOf(
            TocEntry("Ch 12", "$proxyOneOrigin/library/view/-/$isbn/c12.xhtml", isSub = false, depth = 0),
            TocEntry("Ch 13", "$proxyOneOrigin/library/view/-/$isbn/c13.xhtml", isSub = false, depth = 0),
            TocEntry("Ch 14", "$proxyOneOrigin/library/view/-/$isbn/c14.xhtml", isSub = false, depth = 0)
        )
        val current = "$proxyTwoOrigin/library/view/comptia-security-study/$isbn/c13.xhtml"

        val state = ReaderUiStateDeriver.deriveNavState(
            currentUrl = current,
            chapterToc = toc,
            domPrevUrl = "",
            domNextUrl = current, // self-pointing DOM link should be ignored
            activeOrigin = proxyTwoOrigin,
            isLoading = false,
            chromeVisible = true,
            isFullscreen = false,
            inReaderMode = true
        )

        assertEquals(1, state.activeTocIndex)
        assertEquals("Section 2 of 3", state.tocSubtitle)
        assertTrue(state.canPrev)
        assertTrue(state.canNext)
        assertTrue(state.showNavBar)
        assertEquals("$proxyTwoOrigin/library/view/-/$isbn/c12.xhtml", state.prevUrl)
        assertEquals("$proxyTwoOrigin/library/view/-/$isbn/c14.xhtml", state.nextUrl)

        val loadingState = state.copy(isLoading = true)
        assertFalse(
            ReaderUiStateDeriver.deriveNavState(
                currentUrl = current,
                chapterToc = toc,
                domPrevUrl = "",
                domNextUrl = "",
                activeOrigin = proxyTwoOrigin,
                isLoading = loadingState.isLoading,
                chromeVisible = true,
                isFullscreen = false,
                inReaderMode = true
            ).canNext
        )
    }

    @Test
    fun `deriveNavState with official TOC ignores stale DOM link that skips a chapter`() {
        val toc = listOf(
            TocEntry("Ch 12", "$proxyOneOrigin/library/view/-/$isbn/c12.xhtml", isSub = false, depth = 0),
            TocEntry("Ch 13", "$proxyOneOrigin/library/view/-/$isbn/c13.xhtml", isSub = false, depth = 0),
            TocEntry("Ch 14", "$proxyOneOrigin/library/view/-/$isbn/c14.xhtml", isSub = false, depth = 0)
        )
        val current = "$proxyTwoOrigin/library/view/comptia-security-study/$isbn/c12.xhtml"
        val state = ReaderUiStateDeriver.deriveNavState(
            currentUrl = current,
            chapterToc = toc,
            domPrevUrl = "",
            domNextUrl = "$proxyTwoOrigin/library/view/comptia-security-study/$isbn/c14.xhtml",
            activeOrigin = proxyTwoOrigin,
            isLoading = false,
            chromeVisible = true,
            isFullscreen = false,
            inReaderMode = true,
            hasOfficialToc = true
        )
        assertEquals("$proxyTwoOrigin/library/view/-/$isbn/c13.xhtml", state.nextUrl)
    }
}
