package app.libraryproxyreader.reader

/**
 * Rules for loading a chapter by fetching its raw file from the signed-in engine page instead of
 * navigating there. A book uses fetching only after a fetched chapter parsed into the same blocks
 * as the navigated one; anything else falls back to navigation.
 */
class FastChapterFetch(
    private val maxFailures: Int = 2,
    private val pauseMs: Long = 60_000L
) {
    private val trustedSheets = HashMap<String, Set<String>>()
    private val rejected = HashSet<String>()
    private val failures = HashMap<String, Int>()
    private var pausedUntil = 0L

    fun needsVerification(bookId: String): Boolean =
        bookId.isNotBlank() && bookId !in trustedSheets && bookId !in rejected

    fun isTrusted(bookId: String): Boolean = bookId in trustedSheets && bookId !in rejected

    fun trust(bookId: String, sheets: Set<String>) {
        trustedSheets[bookId] = sheets
    }

    /** The engine page is about to change, and its styling with it: verify again. */
    fun distrust(bookId: String) {
        trustedSheets.remove(bookId)
    }

    fun reject(bookId: String) {
        rejected.add(bookId)
    }

    /** A chapter with other stylesheets or content root than the verified one may not match. */
    fun knowsSheets(bookId: String, sheets: Set<String>): Boolean =
        trustedSheets[bookId] == sheets

    fun recordSuccess(bookId: String) {
        failures.remove(bookId)
    }

    /** Repeated failures in a row stop further attempts for the book. */
    fun recordFailure(bookId: String) {
        val count = (failures[bookId] ?: 0) + 1
        failures[bookId] = count
        if (count >= maxFailures) reject(bookId)
    }

    /** The server asked us to slow down. */
    fun pause(now: Long) {
        pausedUntil = now + pauseMs
    }

    fun isPaused(now: Long): Boolean = now < pausedUntil

    companion object {
        private val CHAPTER_PATH = Regex("^/library/view/[^/]+/([^/]+)/(.+)$", RegexOption.IGNORE_CASE)
        private val HREF = Regex("""href="([^"]*)"""")
        private val WHITESPACE = Regex("""\s+""")

        fun isThrottled(status: Int): Boolean = status == 429 || status == 503

        /** A network or server error says nothing about whether the book can be fetched. */
        fun isTransient(status: Int): Boolean = status == 0 || status >= 500

        /**
         * What a fetched file must share with the verified one, or null if it has neither a
         * chapter content marker nor stylesheets and so can't be told apart from an error page.
         */
        fun signature(marked: Boolean, sheets: Set<String>): Set<String>? =
            if (!marked && sheets.isEmpty()) null else sheets + if (marked) "root:marked" else "root:body"

        /** True if a navigated chapter links a page of its book that the TOC doesn't list. */
        fun linksUnlistedPage(chapter: CachedChapter, tocUrls: List<String>): Boolean {
            val listed = tocUrls.mapTo(HashSet()) { ReaderSessionController.canonicalChapterKey(it) }
            val book = ReaderSessionController.bookIdentity(chapter.url)
            return listOf(chapter.prevUrl, chapter.nextUrl).any {
                it.isNotBlank() && ReaderSessionController.bookIdentity(it) == book &&
                    !ReaderSessionController.isBookOverviewUrl(it) &&
                    ReaderSessionController.canonicalChapterKey(it) !in listed
            }
        }

        /** Server path of the chapter's raw file, or null if [chapterUrl] isn't a chapter. */
        fun filesApiPath(chapterUrl: String): String? {
            val match = CHAPTER_PATH.find(ReaderSessionController.extractPath(chapterUrl)) ?: return null
            val (isbn, file) = match.destructured
            if (file.endsWith("/") || file.split('/').any { it == ".." || it == "." }) return null
            return "/api/v2/epubs/urn:orm:book:$isbn/files/$file"
        }

        /**
         * Null if both chapters render the same, otherwise where they first differ, with the
         * book text only if [excerpts]. The spelling of links within the book is ignored.
         */
        fun firstDifference(navigated: CachedChapter, fetched: CachedChapter, excerpts: Boolean = false): String? {
            val url = ReaderSessionController.normalizeCacheKey(navigated.url)
            fun render(chapter: CachedChapter): List<ReaderBlock> =
                ChapterHtmlParser.parse(
                    chapterUrl = url,
                    chapterTitle = navigated.title,
                    rawHtml = chapter.html,
                    includeChapterMarker = true
                )

            val expected = render(navigated)
            val actual = render(fetched)
            val left = expected.map { comparable(url, it) }
            val right = actual.map { comparable(url, it) }
            val index = left.indices.firstOrNull { left[it] != right.getOrNull(it) }
                ?: if (right.size > left.size) left.size else return null
            val summary = "block $index of ${left.size}/${right.size}: " +
                "${expected.getOrNull(index)?.javaClass?.simpleName} != ${actual.getOrNull(index)?.javaClass?.simpleName}"
            return if (excerpts) "$summary ${left.getOrNull(index)?.take(160)} != ${right.getOrNull(index)?.take(160)}" else summary
        }

        private fun comparable(chapterUrl: String, block: ReaderBlock): String {
            val resolved = HREF.replace(block.toString()) {
                val href = it.groupValues[1]
                val full = if (href.startsWith("#")) chapterUrl + href
                else ChapterHtmlParser.resolveUrl(chapterUrl, href)
                "href=\"$full\""
            }
            // Only the book's own origins are interchangeable; other hosts must match.
            val schemeEnd = chapterUrl.indexOf("://")
            val origin = chapterUrl.substring(0, chapterUrl.indexOf('/', schemeEnd + 3))
            val local = resolved.replace("$origin/", "/").replace("https://learning.oreilly.com/", "/")
            return if (block is ReaderBlock.CodeBlock) local else WHITESPACE.replace(local, " ")
        }
    }
}
