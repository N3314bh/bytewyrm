package app.libraryproxyreader.reader

import java.util.concurrent.ConcurrentHashMap

enum class HiddenLoadPurpose {
    IDLE,
    DISPLAY,
    APPEND,
    PREPEND,
    PRELOAD
}

data class HiddenLoadRequest(
    val token: Long,
    val purpose: HiddenLoadPurpose,
    val expectedUrl: String,
    val expectedBookKey: String
)

data class TocEntry(
    val title: String,
    val url: String,
    val isSub: Boolean,
    val depth: Int = if (isSub) 1 else 0
)

data class BookChapterMeta(
    val url: String,
    val file: String,
    val title: String,
    val duration: Int,
    val depth: Int = 0
)

data class CachedChapter(
    val url: String,
    val title: String,
    val html: String,
    val prevUrl: String,
    val nextUrl: String
)

/**
 * Pure-Kotlin state and token guard for coordinating the hidden WebView engine
 * with the visible native reader without cross-book or cross-chapter race conditions.
 */
class ReaderSessionController {

    private var nextToken = 1L

    var activeRequest: HiddenLoadRequest? = null
        private set

    val activePurpose: HiddenLoadPurpose
        get() = activeRequest?.purpose ?: HiddenLoadPurpose.IDLE

    val activeUrl: String?
        get() = activeRequest?.expectedUrl

    val activeToken: Long?
        get() = activeRequest?.token

    fun beginHiddenLoad(purpose: HiddenLoadPurpose, url: String): HiddenLoadRequest {
        val cleanUrl = normalizeCacheKey(url)
        val req = HiddenLoadRequest(
            token = nextToken++,
            purpose = purpose,
            expectedUrl = cleanUrl,
            expectedBookKey = bookIdentity(cleanUrl)
        )
        activeRequest = req
        return req
    }

    fun upgradeActivePreloadTo(purpose: HiddenLoadPurpose, targetUrl: String): Boolean {
        val req = activeRequest ?: return false
        val targetCanonical = canonicalChapterKey(targetUrl)
        val reqCanonical = canonicalChapterKey(req.expectedUrl)
        if (req.purpose == HiddenLoadPurpose.PRELOAD && reqCanonical == targetCanonical) {
            activeRequest = req.copy(purpose = purpose)
            return true
        }
        return false
    }

    fun clearActiveRequest() {
        activeRequest = null
    }

    /**
     * Checks whether a chapter extraction emitted by the hidden WebView matches the
     * currently active request. Rejects stale extractions from a previously loaded book
     * or a different chapter when serving a DISPLAY request.
     */
    fun shouldAcceptDisplayExtraction(extractedUrl: String): Boolean {
        val req = activeRequest ?: return false
        if (req.purpose != HiddenLoadPurpose.DISPLAY) return false
        val extractedBook = bookIdentity(extractedUrl)
        if (req.expectedBookKey.isNotBlank() && extractedBook != req.expectedBookKey) {
            return false
        }
        if (isBookOverviewUrl(req.expectedUrl)) {
            return true
        }
        val expectedFile = extractFileName(req.expectedUrl)
        val extractedFile = extractFileName(extractedUrl)
        return expectedFile.isBlank() || extractedFile == expectedFile
    }

    /**
     * Checks whether a background/silent extraction (APPEND, PREPEND, PRELOAD) matches the
     * chapter actually requested. Prevents stale extractions from the previous page during
     * SPA transitions from poisoning the cache or prematurely clearing activeRequest.
     */
    fun shouldAcceptBackgroundExtraction(extractedUrl: String): Boolean {
        val req = activeRequest ?: return false
        if (req.purpose == HiddenLoadPurpose.IDLE || req.purpose == HiddenLoadPurpose.DISPLAY) {
            return false
        }
        val extractedBook = bookIdentity(extractedUrl)
        if (req.expectedBookKey.isNotBlank() && extractedBook != req.expectedBookKey) {
            return false
        }
        val expectedFile = extractFileName(req.expectedUrl)
        val extractedFile = extractFileName(extractedUrl)
        return expectedFile.isBlank() || extractedFile == expectedFile
    }

    /**
     * Determines whether a background/hidden extraction may alias its cached entry
     * under the requested URL key. Only allowed for book overview URLs within the same book
     * (aliasing one chapter URL under a different chapter URL poisons prev/next links).
     */
    fun canAliasUnderRequestedKey(extractedUrl: String): Boolean {
        val req = activeRequest ?: return false
        if (req.expectedUrl.isBlank() || req.expectedBookKey.isBlank()) return false
        if (bookIdentity(extractedUrl) != req.expectedBookKey) return false
        return isBookOverviewUrl(req.expectedUrl)
    }

    /**
     * Accepts a fetched/observed TOC only if it belongs to the currently active book.
     */
    fun shouldApplyBookToc(tocBookKey: String, activeChapterUrl: String): Boolean {
        if (tocBookKey.isBlank()) return false
        if (activeChapterUrl.isBlank()) return true
        return bookIdentity(activeChapterUrl) == bookIdentity(tocBookKey)
    }

    companion object {
        private val BOOK_KEY_REGEX = Regex("(/library/view/[^/]+/[^/]+/|/videos/[^/]+/[^/]+/|/course/[^/]+/[^/]+/)")
        private val BOOK_ISBN_REGEX = Regex("/(?:library/view|videos|course)/[^/]+/([^/]+)/", RegexOption.IGNORE_CASE)
        private val BOOK_OVERVIEW_REGEX = Regex("^/library/view/[^/]+/[^/]+/?$")

        fun normalizeCacheKey(url: String): String = url.substringBefore("#")

        /**
         * Rewrites any O'Reilly or proxied O'Reilly URL (e.g. from different library proxies or plain
         * learning.oreilly.com) onto the currently active library proxy origin, preserving
         * path, query, and fragment. Returns the original URL unchanged if either input is
         * blank or not an O'Reilly URL.
         */
        fun rewriteToActiveOrigin(url: String, activeOrigin: String): String {
            val cleanOrigin = activeOrigin.trim().trimEnd('/')
            if (url.isBlank() || cleanOrigin.isBlank()) return url
            val schemeEnd = url.indexOf("://")
            if (schemeEnd < 0) return url
            val pathStart = url.indexOf('/', schemeEnd + 3)
            val hostPart = (if (pathStart >= 0) url.substring(schemeEnd + 3, pathStart) else url.substring(schemeEnd + 3))
                .lowercase()
            val isOreilly = hostPart.contains("oreilly.com") || hostPart.contains("oreilly-com")
            if (!isOreilly) return url
            val pathAndRest = if (pathStart >= 0) url.substring(pathStart) else "/"
            return "$cleanOrigin$pathAndRest"
        }

        fun isBookEntryUrl(url: String): Boolean {
            val lower = url.lowercase()
            if (lower.contains("temporary-access") || lower.contains("/login")) return false
            return lower.contains("/library/view/") ||
                lower.contains("/videos/") ||
                lower.contains("/course/")
        }

        fun extractBookIsbn(url: String): String {
            val clean = url.substringBefore("#").substringBefore("?")
            val match = BOOK_ISBN_REGEX.find(clean) ?: return ""
            return match.groupValues[1]
        }

        fun buildCoverUrl(url: String): String {
            val isbn = extractBookIsbn(url)
            if (isbn.isBlank()) return ""
            return "https://learning.oreilly.com/library/cover/$isbn/400w/"
        }

        private val BOOK_SLUG_REGEX = Regex("/(?:library/view|videos|course)/([^/]+)/[^/]+/", RegexOption.IGNORE_CASE)
        private val CHAPTER_LIKE_REGEX = Regex(
            """^(chapter\s+\d+|part\s+[ivx\d]+|section\s+\d+|\d+[\.\s]+|appendix\b|preface\b|foreword\b|afterword\b|epilogue\b|introduction\b|conclusion\b|summary\b|exercises\b|acknowledgments?\b|about\s+the\s+authors?\b|contributors\b|glossary\b|index\b|copyright\b|colophon\b|dedication\b|title\s+page\b|table\s+of\s+contents\b|cover\b)""",
            RegexOption.IGNORE_CASE
        )
        private val TITLE_STOP_WORDS = setOf(
            "the", "and", "for", "with", "from", "into", "your", "that", "this", "are", "you", "how", "using"
        )

        /**
         * Strips chapter prefixes and O'Reilly suffixes so Home & History display only the complete book title.
         * Handles O'Reilly's "<Chapter> | <Book Title>" and "<Chapter> - <Book Title>" formats (in either order),
         * ignores generic viewer titles like "Universal Content Viewer", and prefers the URL book slug whenever
         * the raw title looks like a chapter/section name or doesn't match the book slug.
         */
        fun extractBookTitle(rawTitle: String, url: String = ""): String {
            val slugTitle = slugToTitle(url)
            var title = rawTitle.trim()
            if (title.isBlank() ||
                title.startsWith("http://", true) ||
                title.startsWith("https://", true) ||
                title.equals("Universal Content Viewer", ignoreCase = true)
            ) {
                return slugTitle.ifBlank { title }
            }
            // Strip trailing site/format suffixes such as "| O'Reilly", "- O'Reilly", "[Book]".
            title = title
                .replace(Regex("""\s*\|\s*O['’]Reilly.*$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s*[-–—]\s*O['’]Reilly.*$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s*\[(Book|Video|Course|Audiobook|Live Event)\]\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()

            // O'Reilly's primary reader format: "<Chapter Title> | <Book Title>" (occasionally reversed).
            if (title.contains('|')) {
                val pipeParts = title.split('|')
                    .map { it.trim() }
                    .filter { it.isNotBlank() && !it.equals("Universal Content Viewer", ignoreCase = true) }
                if (pipeParts.size >= 2) {
                    if (slugTitle.isNotBlank()) {
                        val best = pipeParts.maxByOrNull { slugOverlapScore(it, slugTitle) }
                        if (best != null && slugOverlapScore(best, slugTitle) > 0.0) {
                            return best
                        }
                    }
                    val candidate = pipeParts.last()
                    if (candidate.length >= 3 && !CHAPTER_LIKE_REGEX.containsMatchIn(candidate)) {
                        return candidate
                    }
                }
            }

            // Secondary format: "<Chapter Title> - <Book Title>".
            val dashParts = title.split(Regex("""\s+[-–—]\s+"""))
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (dashParts.size >= 2) {
                if (slugTitle.isNotBlank()) {
                    // Keep the full title if the whole string already matches the book slug.
                    if (matchesBookSlug(title, slugTitle) && !CHAPTER_LIKE_REGEX.containsMatchIn(title)) {
                        return title
                    }
                    val best = dashParts.maxByOrNull { slugOverlapScore(it, slugTitle) }
                    if (best != null && matchesBookSlug(best, slugTitle) && !CHAPTER_LIKE_REGEX.containsMatchIn(best)) {
                        return best
                    }
                } else {
                    val candidate = dashParts.last()
                    if (candidate.length >= 3 && !CHAPTER_LIKE_REGEX.containsMatchIn(candidate)) {
                        return candidate
                    }
                }
            }

            // If what remains looks like a chapter/front-matter title, or has little overlap with
            // the book URL slug, prefer the prettified book title from the URL.
            if (slugTitle.isNotBlank()) {
                if (CHAPTER_LIKE_REGEX.containsMatchIn(title) || !matchesBookSlug(title, slugTitle)) {
                    return slugTitle
                }
            }

            return title.ifBlank { slugTitle }
        }

        private fun significantWords(text: String): Set<String> =
            text.lowercase()
                .split(Regex("""[^a-z0-9]+"""))
                .filter { it.length >= 3 && it !in TITLE_STOP_WORDS }
                .toSet()

        private fun slugOverlapScore(candidate: String, slugTitle: String): Double {
            val slugWords = significantWords(slugTitle)
            if (slugWords.isEmpty()) return 0.0
            val candWords = significantWords(candidate)
            if (candWords.isEmpty()) return 0.0
            val overlap = slugWords.count { it in candWords }
            return overlap.toDouble() / slugWords.size.toDouble()
        }

        private fun matchesBookSlug(candidate: String, slugTitle: String): Boolean {
            val slugWords = significantWords(slugTitle)
            val candWords = significantWords(candidate)
            if (slugWords.isEmpty() || candWords.isEmpty()) return false
            val overlap = slugWords.count { it in candWords }
            return overlap >= 2 || (overlap.toDouble() / slugWords.size.toDouble()) >= 0.4
        }

        /**
         * The title a book's history entry keeps. Chapter pages only report chapter names, so the
         * stored title stays, and a new entry starts from the URL slug until the catalog title
         * replaces it (see BookTitleResolver).
         */
        fun pickHistoryTitle(existingTitle: String, newTitle: String, url: String): String =
            existingTitle.ifBlank { slugToTitle(url).ifBlank { newTitle.trim() } }

        /**
         * A history entry's title as shown. It is already a book title, so unlike a raw page
         * title it isn't second-guessed: "Introduction to Algorithms" is not a chapter.
         */
        fun historyDisplayTitle(title: String, url: String): String {
            val stored = title.trim()
            val unusable = stored.isBlank() || stored.startsWith("http://", true) ||
                stored.startsWith("https://", true) || stored.equals("Universal Content Viewer", ignoreCase = true)
            return if (unusable) slugToTitle(url).ifBlank { stored } else stored
        }

        fun isLikelySlugTitle(title: String, url: String): Boolean {
            val t = title.trim()
            if (t.isBlank()) return true
            val slug = slugToTitle(url)
            return slug.isNotBlank() && t.equals(slug, ignoreCase = true)
        }

        private fun slugToTitle(url: String): String {
            val slug = BOOK_SLUG_REGEX.find(url.substringBefore("#").substringBefore("?"))
                ?.groupValues?.getOrNull(1)
                .orEmpty()
            if (slug.isBlank()) return ""
            return slug.split('-')
                .filter { it.isNotBlank() }
                .joinToString(" ") { word ->
                    word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
        }

        fun extractPath(url: String): String {
            val withoutFrag = url.substringBefore("#").substringBefore("?")
            val schemeEnd = withoutFrag.indexOf("://")
            val pathStart = if (schemeEnd >= 0) {
                withoutFrag.indexOf('/', schemeEnd + 3)
            } else {
                withoutFrag.indexOf('/')
            }
            return if (pathStart >= 0) withoutFrag.substring(pathStart) else ""
        }

        fun extractBookKey(url: String): String {
            val clean = url.substringBefore("#").substringBefore("?").lowercase()
            return BOOK_KEY_REGEX.find(clean)?.value ?: clean
        }

        /**
         * The stored URLs from [historyUrls] that belong to the same book as [url]. An overview
         * URL without its trailing slash counts as the same book.
         */
        fun historyUrlsForBook(historyUrls: List<String>, url: String): List<String> {
            if (url.isBlank()) return emptyList()
            fun key(value: String) =
                extractBookKey(value.substringBefore("#").substringBefore("?").trimEnd('/') + "/")
            val target = key(url)
            return historyUrls.filter { key(it) == target }
        }

        /** Results of pure URL-to-key functions; scrolling asks for the same ones every frame. */
        private val canonicalKeys = ConcurrentHashMap<String, String>()
        private val bookIdentities = ConcurrentHashMap<String, String>()
        private val fileNames = ConcurrentHashMap<String, String>()
        private const val MAX_MEMOIZED_URLS = 4_000

        private inline fun memoize(
            memo: ConcurrentHashMap<String, String>,
            url: String,
            compute: () -> String
        ): String {
            memo[url]?.let { return it }
            if (memo.size >= MAX_MEMOIZED_URLS) memo.clear()
            return compute().also { memo[url] = it }
        }

        fun extractFileName(url: String): String = memoize(fileNames, url) { computeFileName(url) }

        private fun computeFileName(url: String): String {
            val path = extractPath(url).lowercase().trimEnd('/')
            if (path.isBlank()) return ""
            return path.substringAfterLast('/')
        }

        fun isBookOverviewUrl(url: String): Boolean {
            return BOOK_OVERVIEW_REGEX.matches(extractPath(url).lowercase())
        }

        fun bookIdentity(url: String): String = memoize(bookIdentities, url) {
            extractBookIsbn(url).lowercase().ifBlank { extractBookKey(url) }
        }

        /**
         * Proxy-, slug-, query-, and fragment-independent chapter identity used for cache lookups,
         * continuous-scroll deduplication, anchor jumps, and TOC/progress matching.
         */
        fun canonicalChapterKey(url: String): String =
            memoize(canonicalKeys, url) { computeCanonicalChapterKey(url) }

        private fun computeCanonicalChapterKey(url: String): String {
            if (url.isBlank()) return ""
            val clean = url.substringBefore("#").substringBefore("?").trim()
            val bookId = bookIdentity(clean)
            val file = extractFileName(clean)
            if (bookId.isNotBlank() && file.isNotBlank() && extractBookIsbn(clean).isNotBlank()) {
                return "$bookId|$file"
            }
            return clean.lowercase().trimEnd('/')
        }

        fun findAdjacentTocUrl(url: String, delta: Int, toc: List<TocEntry>): String {
            if (url.isBlank() || toc.isEmpty()) return ""
            val activeKey = normalizeCacheKey(url)
            val activeBookId = bookIdentity(activeKey)
            val activeFile = extractFileName(activeKey)
            val activeOrigin = runCatching {
                val u = java.net.URI(activeKey)
                val scheme = u.scheme?.takeIf { it.isNotBlank() } ?: return@runCatching ""
                val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching ""
                val port = if (u.port > 0) ":${u.port}" else ""
                "$scheme://$host$port"
            }.getOrDefault("")

            // Collect distinct chapter-level URLs in full TOC order (deduplicating by bookId + file
            // so subsections pointing to #anchors in the same file don't duplicate the chapter).
            // Walking the full list avoids skipping chapters nested under "Part I / Part II".
            val uniqueFiles = mutableListOf<Pair<String, String>>() // (bookId|file, normalizedUrl)
            val seen = HashSet<String>()
            for (entry in toc) {
                val norm = normalizeCacheKey(entry.url)
                if (norm.isBlank()) continue
                val bk = bookIdentity(norm)
                val fn = extractFileName(norm)
                val id = if (bk.isNotBlank() && fn.isNotBlank()) "$bk|$fn" else norm
                if (seen.add(id)) {
                    uniqueFiles.add(id to norm)
                }
            }
            val activeId = if (activeBookId.isNotBlank() && activeFile.isNotBlank()) {
                "$activeBookId|$activeFile"
            } else {
                activeKey
            }
            val idx = uniqueFiles.indexOfFirst { (id, norm) -> id == activeId || norm == activeKey }
            val targetIdx = idx + delta
            if (idx < 0 || targetIdx !in uniqueFiles.indices) return ""
            val rawTarget = uniqueFiles[targetIdx].second
            return if (activeOrigin.isNotBlank()) {
                rewriteToActiveOrigin(rawTarget, activeOrigin)
            } else {
                rawTarget
            }
        }

        /**
         * Shared resolver for previous/next chapter URLs:
         * 1. When [hasOfficialToc] is true and [currentUrl] is in [toc], prefer the TOC neighbour
         *    so stale DOM links cannot skip chapters.
         * 2. Exception: if [domCandidate] points to a valid page NOT listed in [toc] (cover,
         *    copyright, unlisted front/back matter), allow it so those pages are not skipped.
         * 3. Otherwise fall back to [domCandidate], then [findAdjacentTocUrl].
         */
        fun resolveAdjacentChapterUrl(
            currentUrl: String,
            delta: Int,
            toc: List<TocEntry>,
            domCandidate: String,
            hasOfficialToc: Boolean,
            activeOrigin: String = ""
        ): String {
            val currentCanonical = canonicalChapterKey(currentUrl)
            fun clean(raw: String): String {
                if (raw.isBlank()) return ""
                val rewritten = if (activeOrigin.isNotBlank()) {
                    rewriteToActiveOrigin(raw, activeOrigin)
                } else {
                    raw
                }
                return rewritten.takeIf {
                    canonicalChapterKey(it) != currentCanonical
                }.orEmpty()
            }

            val cleanDom = clean(domCandidate)
            val fromToc = clean(findAdjacentTocUrl(currentUrl, delta, toc))

            if (hasOfficialToc && toc.isNotEmpty()) {
                val tocKeys = toc.map { canonicalChapterKey(it.url) }.toSet()
                val currentInToc = currentCanonical in tocKeys
                if (currentInToc) {
                    val sameBook = bookIdentity(cleanDom) == bookIdentity(currentUrl)
                    val isOverview = isBookOverviewUrl(cleanDom)
                    if (cleanDom.isNotBlank() && sameBook && !isOverview &&
                        canonicalChapterKey(cleanDom) !in tocKeys
                    ) {
                        return cleanDom
                    }
                    return fromToc
                }
            }
            return cleanDom.ifBlank { fromToc }
        }

        fun findCurrentTocIndex(currentUrl: String, toc: List<TocEntry>): Int {
            if (currentUrl.isBlank() || toc.isEmpty()) return -1
            val activeKey = normalizeCacheKey(currentUrl)
            val activeFragment = currentUrl.substringAfter("#", "")
            if (activeFragment.isNotBlank()) {
                val exactFullIdx = toc.indexOfFirst {
                    normalizeCacheKey(it.url) == activeKey &&
                        it.url.substringAfter("#", "") == activeFragment
                }
                if (exactFullIdx >= 0) return exactFullIdx
            }
            val exactIdx = toc.indexOfFirst { normalizeCacheKey(it.url) == activeKey }
            if (exactIdx >= 0) return exactIdx

            val activeFile = extractFileName(activeKey)
            val activeBookId = bookIdentity(activeKey)
            if (activeFile.isBlank()) return -1
            val bookFileIdx = toc.indexOfFirst { entry ->
                val entryKey = normalizeCacheKey(entry.url)
                bookIdentity(entryKey) == activeBookId && extractFileName(entryKey) == activeFile
            }
            if (bookFileIdx >= 0) return bookFileIdx
            return toc.indexOfFirst { entry ->
                extractFileName(normalizeCacheKey(entry.url)) == activeFile
            }
        }

        /**
         * Computes whole-book reading progress (0..100).
         * Uses duration-weighted TOC chapters when available for the active book,
         * falling back to equal-weighted TOC chapters, and only using single-chapter %
         * when no TOC exists for the active book.
         */
        fun computeOverallBookProgress(
            chapterUrl: String,
            chapterPercent: Int,
            bookTocBookKey: String,
            bookChapters: List<BookChapterMeta>,
            fallbackToc: List<TocEntry>
        ): Int {
            val clampedChapterPct = chapterPercent.coerceIn(0, 100)
            val activeKey = normalizeCacheKey(chapterUrl)
            val activeCanonical = canonicalChapterKey(activeKey)
            val activeFile = extractFileName(activeKey)
            val activeBookId = bookIdentity(activeKey)
            val tocBookId = bookIdentity(bookTocBookKey)

            return if (bookChapters.isNotEmpty() && activeBookId == tocBookId) {
                val idx = bookChapters.indexOfFirst {
                    canonicalChapterKey(it.url) == activeCanonical || it.file.equals(activeFile, ignoreCase = true)
                }
                if (idx >= 0) {
                    val chapterFrac = clampedChapterPct / 100.0
                    val totalDuration = bookChapters.sumOf { it.duration.toLong() }
                    if (totalDuration > 0L) {
                        val before = bookChapters.take(idx).sumOf { it.duration.toLong() }.toDouble()
                        val current = bookChapters[idx].duration.toDouble()
                        (((before + current * chapterFrac) / totalDuration.toDouble()) * 100.0)
                            .toInt().coerceIn(0, 100)
                    } else {
                        (((idx + chapterFrac) / bookChapters.size.toDouble()) * 100.0)
                            .toInt().coerceIn(0, 100)
                    }
                } else {
                    // Front-matter (cover, copyright, dedication) before the first TOC chapter.
                    0
                }
            } else {
                val topLevel = fallbackToc.filterNot { it.isSub }.map { canonicalChapterKey(it.url) }.distinct()
                val total = topLevel.size
                val idx = topLevel.indexOf(activeCanonical)
                if (total > 0 && idx >= 0) {
                    (((idx + clampedChapterPct / 100.0) / total.toDouble()) * 100.0)
                        .toInt().coerceIn(0, 100)
                } else {
                    clampedChapterPct
                }
            }
        }
    }
}
