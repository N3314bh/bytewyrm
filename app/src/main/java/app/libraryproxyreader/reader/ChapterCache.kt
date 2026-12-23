package app.libraryproxyreader.reader

/**
 * Pure-Kotlin byte-capped LRU cache for extracted chapter HTML in RAM.
 * Evicts the least-recently-used chapters whenever count exceeds [maxChapters]
 * or estimated UTF-16 byte size exceeds [maxBytes].
 */
class ChapterCache(
    private val maxChapters: Int = DEFAULT_MAX_CHAPTERS,
    private val maxBytes: Int = DEFAULT_MAX_BYTES
) {
    private class Parsed(val url: String, val title: String, val blocks: List<ReaderBlock>)

    private class Entry(val chapter: CachedChapter, var parsed: Parsed? = null) {
        // Parsed blocks hold roughly the chapter's text a second time.
        val bytes: Int
            get() = estimateBytes(chapter) + if (parsed != null) chapter.html.length * 2 else 0
    }

    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)
    /** Prev/next links outlive eviction: the chapter may still be on screen. */
    private val links = HashMap<String, Pair<String, String>>()
    var currentBytes: Int = 0
        private set

    val size: Int
        get() = map.size

    private fun canonicalKey(key: String): String =
        ReaderSessionController.canonicalChapterKey(key)

    operator fun get(key: String): CachedChapter? = map[canonicalKey(key)]?.chapter

    /** The page's prev and next links as last seen, blank if none were. */
    fun linksFor(key: String): Pair<String, String> = links[canonicalKey(key)] ?: ("" to "")

    fun containsKey(key: String): Boolean = map.containsKey(canonicalKey(key))

    operator fun set(key: String, chapter: CachedChapter) {
        val normKey = canonicalKey(key)
        if (chapter.prevUrl.isNotBlank() || chapter.nextUrl.isNotBlank()) {
            links[normKey] = chapter.prevUrl to chapter.nextUrl
        }
        map.remove(normKey)?.let { currentBytes -= it.bytes }
        val entry = Entry(chapter)
        map[normKey] = entry
        currentBytes += entry.bytes
        evictIfNeeded()
    }

    /** Keeps [blocks], parsed ahead of time, with [chapter] if that instance is still cached. */
    fun attachParsed(chapter: CachedChapter, url: String, title: String, blocks: List<ReaderBlock>) {
        val entry = map.values.firstOrNull { it.chapter === chapter } ?: return
        currentBytes -= entry.bytes
        entry.parsed = Parsed(url, title, blocks)
        currentBytes += entry.bytes
        evictIfNeeded()
    }

    /** The blocks parsed earlier for exactly this chapter, URL and title, or null. */
    fun parsedFor(chapter: CachedChapter, url: String, title: String): List<ReaderBlock>? =
        map.values.firstOrNull { it.chapter === chapter }?.parsed
            ?.takeIf { it.url == url && it.title == title }
            ?.blocks

    fun remove(key: String): CachedChapter? {
        val removed = map.remove(canonicalKey(key)) ?: return null
        currentBytes -= removed.bytes
        if (currentBytes < 0) currentBytes = 0
        return removed.chapter
    }

    fun clear() {
        map.clear()
        currentBytes = 0
    }

    fun trimTo(targetMaxBytes: Int) {
        val it = map.entries.iterator()
        while (currentBytes > targetMaxBytes && it.hasNext()) {
            val entry = it.next()
            currentBytes -= entry.value.bytes
            it.remove()
        }
    }

    private fun evictIfNeeded() {
        val it = map.entries.iterator()
        while ((map.size > maxChapters || currentBytes > maxBytes) && it.hasNext()) {
            val entry = it.next()
            currentBytes -= entry.value.bytes
            it.remove()
        }
        if (currentBytes < 0) currentBytes = 0
    }

    companion object {
        const val DEFAULT_MAX_CHAPTERS = 3 // previous, current, next
        const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024 // 8 MB, including parsed blocks

        fun estimateBytes(chapter: CachedChapter): Int =
            (chapter.html.length + chapter.title.length + chapter.url.length) * 2
    }
}
