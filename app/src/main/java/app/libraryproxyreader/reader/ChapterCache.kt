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
    private val map = LinkedHashMap<String, CachedChapter>(16, 0.75f, true)
    var currentBytes: Int = 0
        private set

    val size: Int
        get() = map.size

    private fun canonicalKey(key: String): String =
        ReaderSessionController.canonicalChapterKey(key)

    operator fun get(key: String): CachedChapter? = map[canonicalKey(key)]

    fun containsKey(key: String): Boolean = map.containsKey(canonicalKey(key))

    operator fun set(key: String, chapter: CachedChapter) {
        val normKey = canonicalKey(key)
        val old = map.remove(normKey)
        if (old != null) {
            currentBytes -= estimateBytes(old)
        }
        val newSize = estimateBytes(chapter)
        map[normKey] = chapter
        currentBytes += newSize
        evictIfNeeded()
    }

    fun clear() {
        map.clear()
        currentBytes = 0
    }

    fun trimTo(targetMaxBytes: Int) {
        val it = map.entries.iterator()
        while (currentBytes > targetMaxBytes && it.hasNext()) {
            val entry = it.next()
            currentBytes -= estimateBytes(entry.value)
            it.remove()
        }
    }

    private fun evictIfNeeded() {
        val it = map.entries.iterator()
        while ((map.size > maxChapters || currentBytes > maxBytes) && it.hasNext()) {
            val entry = it.next()
            currentBytes -= estimateBytes(entry.value)
            it.remove()
        }
        if (currentBytes < 0) currentBytes = 0
    }

    companion object {
        const val DEFAULT_MAX_CHAPTERS = 8
        const val DEFAULT_MAX_BYTES = 4 * 1024 * 1024 // 4 MB

        fun estimateBytes(chapter: CachedChapter): Int =
            (chapter.html.length + chapter.title.length + chapter.url.length) * 2
    }
}
