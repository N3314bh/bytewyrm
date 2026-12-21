package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterCacheTest {

    private fun chapter(id: String, bodySize: Int) = CachedChapter(
        url = "https://learning.oreilly.com/$id",
        title = id,
        html = "x".repeat(bodySize),
        prevUrl = "",
        nextUrl = ""
    )

    @Test
    fun `evicts least recently used when count exceeds limit`() {
        val cache = ChapterCache(maxChapters = 2, maxBytes = 10_000)
        cache["a"] = chapter("a", 10)
        cache["b"] = chapter("b", 10)
        cache["a"] // touch a so b is oldest
        cache["c"] = chapter("c", 10)

        assertEquals(2, cache.size)
        assertTrue(cache.containsKey("a"))
        assertTrue(cache.containsKey("c"))
        assertFalse(cache.containsKey("b"))
    }

    @Test
    fun `evicts least recently used when bytes exceed limit`() {
        val cache = ChapterCache(maxChapters = 10, maxBytes = 500)
        cache["a"] = chapter("a", 120)
        cache["b"] = chapter("b", 120)
        assertEquals(1, cache.size)
        assertFalse(cache.containsKey("a"))
        assertTrue(cache.containsKey("b"))
    }

    @Test
    fun `trimTo reduces memory below target`() {
        val cache = ChapterCache(maxChapters = 10, maxBytes = 100_000)
        cache["a"] = chapter("a", 500)
        cache["b"] = chapter("b", 500)
        cache.trimTo(1200)
        assertEquals(1, cache.size)
        assertTrue(cache.currentBytes <= 1200)
    }
}
