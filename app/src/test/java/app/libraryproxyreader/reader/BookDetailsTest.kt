package app.libraryproxyreader.reader

import app.libraryproxyreader.HistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookDetailsTest {

    private val origin = "https://learning-oreilly-com.proxy.example.org"
    private val overview = "$origin/library/view/fluent-python/9781492056348/"

    private fun history(url: String) = HistoryEntry(url, "Fluent Python", 40, 0L)

    @Test
    fun overviewUrlCoversChaptersAndMissingSlash() {
        assertEquals(overview, BookDetails.overviewUrl("${overview}ch01.html#intro"))
        assertEquals(overview, BookDetails.overviewUrl(overview.trimEnd('/')))
        assertEquals(overview, BookDetails.overviewUrl("$overview?ar="))
        assertEquals("", BookDetails.overviewUrl("$origin/home/"))
    }

    @Test
    fun resumePointIsTheNewestChapterOfTheSameBook() {
        val other = history("$origin/library/view/other/9780000000000/ch09.html")
        val chapter = history("https://learning.oreilly.com/library/view/-/9781492056348/ch03.html")
        val older = history("${overview}ch01.html")
        assertEquals(chapter, BookDetails.resumePoint(listOf(other, chapter, older), overview))
    }

    @Test
    fun anOverviewEntryIsNothingToResume() {
        assertNull(BookDetails.resumePoint(listOf(history(overview)), overview))
        assertNull(BookDetails.resumePoint(emptyList(), overview))
    }

    @Test
    fun searchResponseUsesOnlyTheRequestedBook() {
        val json = """{"results": [
            {"archive_id": "9780000000000", "title": "Another"},
            {"archive_id": "9781492056348", "title": "Fluent Python", "authors": ["Luciano Ramalho", null],
             "publishers": [{"name": "O'Reilly"}], "issued": "2022-03-31T00:00:00Z",
             "virtual_pages": 1012, "language": "en", "description": null}
        ]}"""
        val info = BookDetails.parseSearchResponse(json, "9781492056348")!!
        assertEquals("Fluent Python", info.title)
        assertEquals("Luciano Ramalho", info.authors)
        assertEquals("O'Reilly", info.publisher)
        assertEquals("2022-03-31", info.released)
        assertEquals(1012, info.pages)
        assertEquals("", info.description)
        assertNull(BookDetails.parseSearchResponse(json, "9781111111111"))
        assertNull(BookDetails.parseSearchResponse("<html></html>", "9781492056348"))
    }

    @Test
    fun contentsBecomeChapterLinksWithDepth() {
        val json = """[
            {"title": "Part I", "children": [
                {"title": "Data Model", "reference_id": "9781492056348-/ch01.html",
                 "children": [{"title": "Special Methods", "ourn": "urn:orm:book:1:chapter:ch01.html#special"}]},
                {"title": "Sequences", "url": "/library/view/fluent-python/9781492056348/ch02.html"}
            ]},
            {"title": "API only", "url": "/api/v2/epubs/urn:orm:book:9781492056348/files/x.html"}
        ]"""
        val entries = BookDetails.parseContents(json, overview)
        assertEquals(
            listOf("${overview}ch01.html", "${overview}ch01.html#special", "${overview}ch02.html"),
            entries.map { it.url }
        )
        assertEquals(listOf(0, 1, 0), entries.map { it.depth })
    }

    @Test
    fun storedContentsKeepUrlsAndDepth() {
        val json = """{"bookKey": "x", "items": [{"url": "${overview}ch01.html", "title": "One", "depth": 1}]}"""
        assertEquals(
            listOf(TocEntry("One", "${overview}ch01.html", isSub = true, depth = 1)),
            BookDetails.parseStoredContents(json)
        )
    }
}
