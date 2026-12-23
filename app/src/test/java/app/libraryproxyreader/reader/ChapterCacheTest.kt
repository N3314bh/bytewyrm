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

    @Test
    fun `remove deletes entry and decrements currentBytes`() {
        val cache = ChapterCache(maxChapters = 10, maxBytes = 100_000)
        cache["a"] = chapter("a", 200)
        cache["b"] = chapter("b", 300)
        val before = cache.currentBytes

        val removed = cache.remove("a")
        assertEquals("a", removed?.title)
        assertFalse(cache.containsKey("a"))
        assertTrue(cache.containsKey("b"))
        assertEquals(1, cache.size)
        assertEquals(before - ChapterCache.estimateBytes(removed!!), cache.currentBytes)
    }

    @Test
    fun `parsed result is returned only for the same chapter instance url and title`() {
        val cache = ChapterCache(maxChapters = 10, maxBytes = 100_000)
        val a = chapter("a", 100)
        cache["a"] = a
        val blocks = listOf(ReaderBlock.Paragraph(chapterUrl = a.url, html = "x"))
        cache.attachParsed(a, a.url, a.title, blocks)

        assertEquals(blocks, cache.parsedFor(a, a.url, a.title))
        assertEquals(null, cache.parsedFor(a, a.url, "other title"))
        assertEquals(null, cache.parsedFor(a, a.url + "?x", a.title))
        assertEquals(null, cache.parsedFor(a.copy(), a.url, a.title))
    }

    @Test
    fun `parsed result is dropped on reload and replace and its memory released`() {
        val cache = ChapterCache(maxChapters = 10, maxBytes = 100_000)
        val a = chapter("a", 100)
        cache["a"] = a
        val plain = cache.currentBytes
        cache.attachParsed(a, a.url, a.title, emptyList())
        assertTrue(cache.currentBytes > plain)

        cache["a"] = chapter("a", 100)
        assertEquals(null, cache.parsedFor(a, a.url, a.title))
        assertEquals(plain, cache.currentBytes)

        cache.remove("a")
        cache.attachParsed(a, a.url, a.title, emptyList())
        assertEquals(0, cache.currentBytes)
    }

    @Test
    fun `holds three chapters and remembers the links of evicted ones`() {
        val cache = ChapterCache()
        val base = "https://learning.oreilly.com/library/view/a-book/9781234567890/"
        fun url(n: Int) = "${base}ch0$n.html"
        for (n in 1..4) cache[url(n)] = CachedChapter(url(n), "c$n", "<p>x</p>", "", url(n + 1))
        assertEquals(3, cache.size)
        assertFalse(cache.containsKey(url(1)))
        assertEquals("" to url(2), cache.linksFor(url(1)))
    }
}
