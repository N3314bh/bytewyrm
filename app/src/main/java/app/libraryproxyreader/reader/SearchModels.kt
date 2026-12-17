package app.libraryproxyreader.reader

enum class SearchFormat(val key: String, val label: String, val apiValue: String?) {
    ALL("all", "All", null),
    BOOK("book", "Books", "book"),
    VIDEO("video", "Videos", "video"),
    COURSE("course", "Courses", "on-demand-course"),
    AUDIOBOOK("audiobook", "Audio", "audiobook"),
    PLAYLIST("playlist", "Playlists", "playlist");

    companion object {
        fun fromKey(key: String?): SearchFormat =
            entries.firstOrNull { it.key == key } ?: ALL
    }
}

enum class SearchSort(val key: String, val label: String, val apiValue: String) {
    RELEVANCE("relevance", "Relevance", "relevance"),
    NEWEST("date_added", "Newest", "date_added"),
    POPULAR("popularity", "Popular", "popularity");

    companion object {
        fun fromKey(key: String?): SearchSort =
            entries.firstOrNull { it.key == key } ?: RELEVANCE
    }
}

data class SearchRequest(
    val query: String,
    val format: SearchFormat = SearchFormat.ALL,
    val sort: SearchSort = SearchSort.RELEVANCE,
    val page: Int = 0,
    val limit: Int = 20
)

data class SearchResultItem(
    val url: String,
    val title: String,
    val format: String,
    val authors: String,
    val publisher: String,
    val year: String,
    val description: String,
    val metaSummary: String,
    val coverUrl: String = ""
)

object SearchHelper {

    fun buildApiPath(request: SearchRequest, encode: (String) -> String): String {
        val params = mutableListOf<String>()
        params.add("query=${encode(request.query.trim())}")
        params.add("limit=${request.limit.coerceIn(1, 50)}")
        params.add("page=${request.page.coerceAtLeast(0)}")
        request.format.apiValue?.let { fmt ->
            params.add("formats=${encode(fmt)}")
        }
        if (request.sort != SearchSort.RELEVANCE) {
            params.add("sort=${encode(request.sort.apiValue)}")
        }
        return "/api/v2/search/?${params.joinToString("&")}"
    }

    fun formatDurationOrPages(durationSeconds: Long, virtualPages: Int): String {
        return when {
            durationSeconds >= 3600 -> {
                val hours = durationSeconds / 3600
                val mins = (durationSeconds % 3600) / 60
                if (mins > 0) "${hours}h ${mins}m" else "${hours}h"
            }
            durationSeconds >= 60 -> "${durationSeconds / 60}m"
            virtualPages > 0 -> "$virtualPages pp"
            else -> ""
        }
    }

    fun stripHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return raw
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun buildMetaLine(
        format: String,
        authors: String,
        publisher: String,
        year: String,
        lengthLabel: String
    ): String {
        return listOfNotNull(
            format.takeIf { it.isNotBlank() }?.replace("-", " ")?.uppercase(),
            authors.takeIf { it.isNotBlank() },
            publisher.takeIf { it.isNotBlank() },
            year.takeIf { it.isNotBlank() },
            lengthLabel.takeIf { it.isNotBlank() }
        ).joinToString(" • ")
    }

    fun extractYear(rawDate: String): String {
        val match = Regex("""\b(19|20)\d{2}\b""").find(rawDate)
        return match?.value.orEmpty()
    }

    fun buildHeaderText(
        query: String,
        loadedCount: Int,
        totalCount: Int,
        format: SearchFormat,
        sort: SearchSort
    ): String {
        val countText = if (totalCount > loadedCount) {
            "$loadedCount of $totalCount"
        } else {
            "$loadedCount"
        }
        val qualifiers = buildList {
            if (format != SearchFormat.ALL) add(format.label)
            if (sort != SearchSort.RELEVANCE) add("Sorted: ${sort.label}")
        }
        val suffix = if (qualifiers.isNotEmpty()) " • ${qualifiers.joinToString(" • ")}" else ""
        return "\"$query\" ($countText)$suffix"
    }
}
