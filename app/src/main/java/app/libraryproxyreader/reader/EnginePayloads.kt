package app.libraryproxyreader.reader

import org.json.JSONObject

/** A chapter the engine extracted (or prefetched) from an O'Reilly page. */
data class ChapterPayload(
    val url: String,
    /** Cleaned chapter title; may be blank. */
    val title: String,
    val html: String,
    /** Previous/next chapter links, blank when missing or pointing back at this chapter. */
    val prevUrl: String,
    val nextUrl: String,
    /** DOM-scraped TOC links (sparse); empty when absent. */
    val toc: List<TocEntry>,
    /** True when a prefetch reported failure. */
    val failed: Boolean
) {
    fun toCachedChapter(titleOverride: String = title) = CachedChapter(
        url = url,
        title = titleOverride,
        html = html,
        prevUrl = prevUrl,
        nextUrl = nextUrl
    )
}

/** How a raw-file chapter fetch went; a successful one also parses as a [ChapterPayload]. */
data class FetchedChapterResult(
    val token: Long,
    val status: Int,
    val failed: Boolean,
    val error: String,
    /** The loaded page wasn't ready; says nothing about the book. */
    val retryable: Boolean,
    /** True if the file has the chapter content marker, not just a body. */
    val marked: Boolean,
    /** Stylesheets the chapter file itself links. */
    val sheets: Set<String>
)

/** The official structured TOC for a book. */
data class BookTocPayload(
    /** Lower-cased book key; blank when the payload is unusable. */
    val bookKey: String,
    val chapters: List<BookChapterMeta>
)

/** One page of search results from the O'Reilly search API. */
data class SearchResultsPayload(
    val query: String,
    val ok: Boolean,
    val page: Int,
    val total: Int,
    val hasMore: Boolean,
    val append: Boolean,
    val sort: SearchSort,
    val items: List<SearchResultItem>
)

/** Parses the JSON the injected scripts send back over ReaderBridge. */
object EnginePayloads {

    fun parseChapter(rawJson: String): ChapterPayload {
        val obj = JSONObject(rawJson)
        val url = obj.optString("url")
        val key = ReaderSessionController.normalizeCacheKey(url)
        fun cleanAdjacent(raw: String): String =
            raw.takeIf { it.isNotBlank() && ReaderSessionController.normalizeCacheKey(it) != key }.orEmpty()

        val toc = mutableListOf<TocEntry>()
        obj.optJSONArray("toc")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                toc.add(
                    TocEntry(
                        title = t.optString("title"),
                        url = t.optString("url"),
                        isSub = t.optBoolean("isSub", false)
                    )
                )
            }
        }
        return ChapterPayload(
            url = url,
            title = ChapterHtmlParser.cleanChapterTitle(obj.optString("title")),
            html = obj.optString("html"),
            prevUrl = cleanAdjacent(obj.optString("prevUrl")),
            nextUrl = cleanAdjacent(obj.optString("nextUrl")),
            toc = toc,
            failed = obj.optBoolean("failed", false)
        )
    }

    fun parseFetchResult(rawJson: String): FetchedChapterResult {
        val obj = JSONObject(rawJson)
        val sheets = obj.optJSONArray("sheets")
        return FetchedChapterResult(
            token = obj.optLong("token", -1L),
            status = obj.optInt("status", 0),
            failed = obj.optBoolean("failed", false),
            error = obj.optString("error"),
            retryable = obj.optBoolean("retryable", false),
            marked = obj.optBoolean("marked", false),
            sheets = (0 until (sheets?.length() ?: 0)).map { sheets!!.optString(it) }.toSet()
        )
    }

    fun parseBookToc(rawJson: String): BookTocPayload {
        val obj = JSONObject(rawJson)
        val bookKey = obj.optString("bookKey").lowercase()
        val chapters = mutableListOf<BookChapterMeta>()
        obj.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val url = item.optString("url")
                val file = item.optString("file")
                if (url.isBlank() || file.isBlank()) continue
                if (!url.contains("/library/view/", ignoreCase = true)) continue
                chapters.add(
                    BookChapterMeta(
                        url = url,
                        file = file.lowercase(),
                        title = item.optString("title").ifBlank { file },
                        duration = item.optInt("duration", 0).coerceAtLeast(0),
                        depth = item.optInt("depth", 0).coerceAtLeast(0)
                    )
                )
            }
        }
        return BookTocPayload(bookKey, chapters)
    }

    fun parseSearchResults(
        rawJson: String,
        defaultSort: SearchSort
    ): SearchResultsPayload {
        val obj = JSONObject(rawJson)
        val items = mutableListOf<SearchResultItem>()
        obj.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                parseSearchItem(item)?.let(items::add)
            }
        }
        return SearchResultsPayload(
            query = obj.optString("query"),
            ok = obj.optBoolean("ok", false),
            page = obj.optInt("page", 0),
            total = obj.optInt("total", 0),
            hasMore = obj.optBoolean("hasMore", false),
            append = obj.optBoolean("append", false),
            sort = SearchSort.fromKey(obj.optString("sort", defaultSort.key)),
            items = items
        )
    }

    private fun parseSearchItem(item: JSONObject): SearchResultItem? {
        val url = item.optString("url")
        if (url.isBlank()) return null
        if (!item.optString("format", SearchHelper.BOOK_FORMAT).equals(SearchHelper.BOOK_FORMAT, ignoreCase = true) ||
            !ReaderSessionController.isBookEntryUrl(url)
        ) {
            return null
        }
        val title = item.optString("title")
        val authors = item.optString("authors")
        val publisher = item.optString("publisher")
        val year = SearchHelper.extractYear(item.optString("issued"))
        val lengthLabel = SearchHelper.formatDurationOrPages(
            item.optLong("durationSeconds", 0L),
            item.optInt("virtualPages", 0)
        )
        val fallbackMeta = SearchHelper.buildMetaLine(
            format = "",
            authors = authors,
            publisher = publisher,
            year = "",
            lengthLabel = lengthLabel
        )
        return SearchResultItem(
            url = url,
            title = title,
            format = item.optString("format", "book"),
            authors = authors,
            publisher = publisher,
            year = listOfNotNull(
                year.takeIf { it.isNotBlank() },
                lengthLabel.takeIf { it.isNotBlank() }
            ).joinToString(" • "),
            description = SearchHelper.stripHtml(item.optString("description")),
            metaSummary = listOfNotNull(
                authors.takeIf { it.isNotBlank() },
                publisher.takeIf { it.isNotBlank() }
            ).joinToString(" • ").ifBlank { fallbackMeta },
            coverUrl = item.optString("coverUrl")
        )
    }
}
