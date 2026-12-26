package app.libraryproxyreader.reader

import app.libraryproxyreader.HistoryEntry
import org.json.JSONArray
import org.json.JSONObject

/** What the list the user tapped already knows about a book, shown until the catalog answers. */
data class BookPreview(
    val title: String = "",
    val authors: String = "",
    val publisher: String = "",
    val description: String = "",
    val coverUrl: String = ""
)

/** A book's catalog entry. Fields the catalog leaves out are blank or 0. */
data class BookInfo(
    val title: String,
    val authors: String,
    val publisher: String,
    /** "yyyy-mm-dd", or blank. */
    val released: String,
    val pages: Int,
    val durationSeconds: Long,
    /** ISO 639 code such as "en". */
    val language: String,
    /** May contain HTML. */
    val description: String,
    val coverUrl: String
)

/** Parsing and lookups behind the book page shown before reading. */
object BookDetails {

    private val OVERVIEW_PREFIX = Regex("""^([^?#]*?/library/view/[^/?#]+/[^/?#]+)""", RegexOption.IGNORE_CASE)
    private val BOOK_PATH = Regex("""/library/view/[^/]+/[^/]+/""", RegexOption.IGNORE_CASE)
    private val RELEASE_DATE = Regex("""^\d{4}-\d{2}-\d{2}""")
    private const val MAX_TOC_DEPTH = 8

    /** The book's overview URL for any URL inside it, or "" if [url] isn't a book. */
    fun overviewUrl(url: String): String =
        OVERVIEW_PREFIX.find(url)?.let { "${it.groupValues[1]}/" }.orEmpty()

    /**
     * Where reading the book at [url] stopped: its most recent chapter in [history] (newest
     * first), or null if it was never read. An overview entry holds no position.
     */
    fun resumePoint(history: List<HistoryEntry>, url: String): HistoryEntry? {
        val overview = overviewUrl(url)
        if (overview.isBlank()) return null
        val book = ReaderSessionController.bookIdentity(overview)
        return history.firstOrNull {
            val entryOverview = overviewUrl(it.url)
            entryOverview.isNotBlank() &&
                ReaderSessionController.bookIdentity(entryOverview) == book &&
                !ReaderSessionController.isBookOverviewUrl(it.url)
        }
    }

    /** The search API's entry for the book with [isbn], or null. Other books it returns are ignored. */
    fun parseSearchResponse(json: String, isbn: String): BookInfo? {
        if (isbn.isBlank()) return null
        val results = runCatching { JSONObject(json).optJSONArray("results") }.getOrNull() ?: return null
        val book = (0 until results.length())
            .mapNotNull { results.optJSONObject(it) }
            .firstOrNull { item ->
                item.text("archive_id").equals(isbn, ignoreCase = true) ||
                    item.text("isbn").equals(isbn, ignoreCase = true) ||
                    item.text("web_url").contains("/$isbn/", ignoreCase = true)
            } ?: return null
        return BookInfo(
            title = book.text("title"),
            authors = book.names("authors"),
            publisher = book.names("publishers"),
            released = RELEASE_DATE.find(book.text("issued"))?.value.orEmpty(),
            pages = book.optInt("virtual_pages", 0).coerceAtLeast(0),
            durationSeconds = book.optLong("duration_seconds", 0L).coerceAtLeast(0L),
            language = book.text("language"),
            description = book.text("description"),
            coverUrl = book.text("cover_url")
        )
    }

    /**
     * The /table-of-contents/ response of the book at [bookUrl] as chapter links, following the
     * same rules as the reader's injected `__flattenToc`.
     */
    fun parseContents(json: String, bookUrl: String): List<TocEntry> {
        val overview = overviewUrl(bookUrl)
        val bookPath = BOOK_PATH.find(overview)?.value ?: return emptyList()
        val root = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val entries = LinkedHashMap<String, TocEntry>()

        fun walk(nodes: JSONArray?, depth: Int) {
            if (nodes == null || depth > MAX_TOC_DEPTH) return
            for (i in 0 until nodes.length()) {
                val node = nodes.optJSONObject(i) ?: continue
                val target = chapterTarget(node, bookPath)
                var childDepth = depth
                if (target != null) {
                    val url = overview + target
                    entries.getOrPut(url) {
                        val title = node.text("title").ifBlank { target.substringBefore('#') }
                        TocEntry(title = title, url = url, isSub = depth > 0, depth = depth)
                    }
                    childDepth++
                }
                walk(node.optJSONArray("children"), childDepth)
            }
        }
        walk(root, 0)
        return entries.values.toList()
    }

    /** A table of contents the reader stored, as `{"items": [{url, title, depth}]}`. */
    fun parseStoredContents(json: String): List<TocEntry> {
        val items = runCatching { JSONObject(json).optJSONArray("items") }.getOrNull() ?: return emptyList()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val url = item.text("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val depth = item.optInt("depth", 0).coerceAtLeast(0)
            TocEntry(title = item.text("title"), url = url, isSub = depth > 0, depth = depth)
        }
    }

    /** "file#fragment" within the book for a TOC node, or null if it doesn't point into it. */
    private fun chapterTarget(node: JSONObject, bookPath: String): String? {
        var file = ""
        var fragment = ""
        fun take(raw: String) {
            if (file.isBlank()) file = raw.substringBefore('#').substringBefore('?')
            if (fragment.isBlank()) fragment = raw.substringAfter('#', "")
        }

        val referenceId = node.text("reference_id")
        if ("-/" in referenceId) take(referenceId.substringAfter("-/"))
        val ourn = node.text("ourn")
        if (":chapter:" in ourn) take(ourn.substringAfter(":chapter:"))

        val href = node.text("web_url").ifBlank { node.text("href") }.ifBlank { node.text("url") }
        if (file.isBlank() && href.isNotBlank()) {
            var path = href.substringBefore('#').substringBefore('?')
            if ("://" in path) path = "/" + path.substringAfter("://").substringAfter('/', "")
            val start = path.indexOf(bookPath, ignoreCase = true)
            val inBook = when {
                start >= 0 -> path.substring(start + bookPath.length)
                path.startsWith("/") -> BOOK_PATH.find(path)?.let { path.substring(it.range.last + 1) }.orEmpty()
                else -> path
            }
            if (inBook.isNotBlank()) take(inBook)
        }
        if (fragment.isBlank()) fragment = href.substringAfter('#', "")
        if (fragment.isBlank()) fragment = node.text("fragment").trimStart('#')

        file = file.removePrefix("./").trimStart('/')
        if (file.isBlank() || file.startsWith("api/", ignoreCase = true)) return null
        return if (fragment.isBlank()) file else "$file#$fragment"
    }

    /** The string at [key], with a missing or null value as "". */
    private fun JSONObject.text(key: String): String =
        if (isNull(key)) "" else optString(key).trim()

    /** A list of names, given as strings or `{"name": …}` objects, or a single string. */
    private fun JSONObject.names(key: String): String {
        val array = optJSONArray(key) ?: return text(key)
        return (0 until array.length()).mapNotNull { index ->
            if (array.isNull(index)) return@mapNotNull null
            val name = array.optJSONObject(index)?.text("name") ?: array.optString(index).trim()
            name.takeIf { it.isNotBlank() }
        }.joinToString(", ")
    }
}
