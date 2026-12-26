package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URLEncoder

class SearchHelperTest {

    private val enc: (String) -> String = { URLEncoder.encode(it, Charsets.UTF_8.name()) }

    @Test
    fun buildApiPath_defaultQuery() {
        val path = SearchHelper.buildApiPath(
            SearchRequest(query = "machine learning"),
            enc
        )
        assertEquals("/api/v2/search/?query=machine+learning&limit=20&page=0&formats=book", path)
    }

    @Test
    fun buildApiPath_withSortAndPage() {
        val path = SearchHelper.buildApiPath(
            SearchRequest(
                query = "python",
                sort = SearchSort.NEWEST,
                page = 2,
                limit = 20
            ),
            enc
        )
        assertEquals(
            "/api/v2/search/?query=python&limit=20&page=2&formats=book&sort=date_added",
            path
        )
    }

    @Test
    fun stripHtml_removesTagsAndEntities() {
        val cleaned = SearchHelper.stripHtml("<p>Learn <b>Python</b> &amp; AI&nbsp;fast.</p>")
        assertEquals("Learn Python & AI fast.", cleaned)
    }

    @Test
    fun formatDurationOrPages_handlesHoursMinutesAndPages() {
        assertEquals("2h 15m", SearchHelper.formatDurationOrPages(8100, 0))
        assertEquals("3h", SearchHelper.formatDurationOrPages(10800, 0))
        assertEquals("45m", SearchHelper.formatDurationOrPages(2700, 0))
        assertEquals("420 pp", SearchHelper.formatDurationOrPages(0, 420))
        assertEquals("", SearchHelper.formatDurationOrPages(0, 0))
    }

    @Test
    fun extractYear_findsFourDigitYear() {
        assertEquals("2023", SearchHelper.extractYear("2023-10-05T00:00:00Z"))
        assertEquals("", SearchHelper.extractYear("n/a"))
    }

    @Test
    fun buildHeaderText_includesCountAndSort() {
        val header = SearchHelper.buildHeaderText(
            query = "rust",
            loadedCount = 20,
            totalCount = 140,
            sort = SearchSort.POPULAR
        )
        assertEquals("\"rust\" (20 of 140 books) • Sorted: Popular", header)
    }

    @Test
    fun parseSearchResults_dropsEverythingButBooks() {
        val raw = """{"ok":true,"query":"q","items":[
            {"url":"https://x/library/view/a/1/","format":"book"},
            {"url":"https://x/library/view/b/2/","format":"audiobook"},
            {"url":"https://x/videos/c/3/"}]}"""
        val items = EnginePayloads.parseSearchResults(raw, SearchSort.RELEVANCE).items
        assertEquals(listOf("https://x/library/view/a/1/"), items.map { it.url })
    }
}
