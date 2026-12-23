package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastChapterFetchTest {
    private val base = "https://learning-oreilly-com.proxy.example.org/library/view/a-book/9781234567890/"

    private fun chapter(html: String) = CachedChapter("${base}ch01.html", "One", html, "", "")

    @Test
    fun `files path keeps nested directories and drops query and fragment`() {
        assertEquals(
            "/api/v2/epubs/urn:orm:book:9781234567890/files/text/ch01.xhtml",
            FastChapterFetch.filesApiPath("${base}text/ch01.xhtml?x=1#s2")
        )
        assertNull(FastChapterFetch.filesApiPath(base))
        assertNull(FastChapterFetch.filesApiPath("${base}../secret"))
        assertNull(FastChapterFetch.filesApiPath("https://learning.oreilly.com/search/"))
    }

    @Test
    fun `link spelling and origin do not count as differences`() {
        val navigated = chapter("""<p>See <a href="/library/view/a-book/9781234567890/ch02.html">two</a></p>""")
        val fetched = chapter("""<p>See <a href="ch02.html">two</a></p>""")
        assertNull(FastChapterFetch.firstDifference(navigated, fetched))
    }

    @Test
    fun `missing text and different targets are differences`() {
        val navigated = chapter("""<p>One</p><p>Two <a href="ch02.html">x</a></p>""")
        assertNotNull(FastChapterFetch.firstDifference(navigated, chapter("<p>One</p>")))
        assertNotNull(
            FastChapterFetch.firstDifference(
                navigated,
                chapter("""<p>One</p><p>Two <a href="ch03.html">x</a></p>""")
            )
        )
    }

    @Test
    fun `book is trusted only after verification and dropped after repeated failures`() {
        val fetch = FastChapterFetch()
        assertTrue(fetch.needsVerification("b"))
        assertFalse(fetch.isTrusted("b"))
        fetch.trust("b", setOf("a.css"))
        assertTrue(fetch.isTrusted("b"))
        assertTrue(fetch.knowsSheets("b", setOf("a.css")))
        assertFalse(fetch.knowsSheets("b", setOf("other.css")))
        fetch.recordFailure("b")
        fetch.recordSuccess("b")
        fetch.recordFailure("b")
        assertTrue(fetch.isTrusted("b"))
        fetch.recordFailure("b")
        assertFalse(fetch.isTrusted("b"))
        assertFalse(fetch.needsVerification("b"))
    }

    @Test
    fun `throttling pauses for a while`() {
        val fetch = FastChapterFetch(pauseMs = 100)
        fetch.pause(1_000)
        assertTrue(fetch.isPaused(1_099))
        assertFalse(fetch.isPaused(1_100))
    }

    @Test
    fun `same page anchors match and other hosts differ`() {
        val here = chapter("""<p><a href="${base}ch01.html#fn1">1</a></p>""")
        assertNull(FastChapterFetch.firstDifference(here, chapter("""<p><a href="#fn1">1</a></p>""")))
        assertNotNull(
            FastChapterFetch.firstDifference(
                chapter("""<img src="https://a.example.com/x.png">"""),
                chapter("""<img src="https://b.example.com/x.png">""")
            )
        )
    }

    @Test
    fun `signature must match exactly and error pages have none`() {
        assertNull(FastChapterFetch.signature(marked = false, sheets = emptySet()))
        val fetch = FastChapterFetch()
        fetch.trust("b", FastChapterFetch.signature(true, setOf("/a.css"))!!)
        assertTrue(fetch.knowsSheets("b", FastChapterFetch.signature(true, setOf("/a.css"))!!))
        assertFalse(fetch.knowsSheets("b", FastChapterFetch.signature(true, emptySet())!!))
        assertFalse(fetch.knowsSheets("b", FastChapterFetch.signature(false, setOf("/a.css"))!!))
        fetch.distrust("b")
        assertTrue(fetch.needsVerification("b"))
    }

    @Test
    fun `a neighbour missing from the toc is noticed`() {
        val navigated = CachedChapter("${base}ch01.html", "One", "", "", "${base}interlude.html")
        assertTrue(FastChapterFetch.linksUnlistedPage(navigated, listOf("${base}ch01.html", "${base}ch02.html")))
        assertFalse(FastChapterFetch.linksUnlistedPage(navigated, listOf("${base}ch01.html", "${base}interlude.html")))
    }
}
