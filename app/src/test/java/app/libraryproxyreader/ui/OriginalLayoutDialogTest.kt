package app.libraryproxyreader.ui

import app.libraryproxyreader.reader.CachedChapter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalLayoutDialogTest {

    @Test
    fun `sanitizeHtml preserves code samples with on-prefixed variables and escaped handlers`() {
        val html = """
            <pre>x = 0
            one = 1
            online = True
            only_new = df[a]</pre>
            <p>&lt;button onclick="save()"&gt;Save&lt;/button&gt;</p>
            <script>alert(1)</script>
            <iframe src="https://evil.example"></iframe>
        """.trimIndent()

        val cleaned = OriginalLayoutDialog.sanitizeHtml(html)
        assertTrue(cleaned.contains("one = 1"))
        assertTrue(cleaned.contains("online = True"))
        assertTrue(cleaned.contains("only_new = df[a]"))
        assertTrue(cleaned.contains("</pre>"))
        assertTrue(cleaned.contains("onclick=\"save()\""))
        assertFalse(cleaned.contains("<script"))
        assertFalse(cleaned.contains("<iframe"))
    }

    @Test
    fun `buildDocument preserves sheet order, media attrs, escapes attrs, and neutralizes closing style`() {
        val chapter = CachedChapter(
            url = "https://learning.oreilly.com/library/view/test/9780000000001/ch01.html",
            title = "Ch 1",
            html = "<p>Hello</p>",
            prevUrl = "",
            nextUrl = ""
        )
        val style = CapturedPageStyle(
            url = chapter.url,
            sheets = listOf(
                CapturedStyleSheet(isLink = false, content = "p { color: red; }</style><script>x</script>", media = ""),
                CapturedStyleSheet(isLink = true, content = "https://cdn.example/a.css?x=1&y=2", media = "print"),
                CapturedStyleSheet(isLink = false, content = ".b { font-weight: bold; }", media = "screen")
            ),
            readableCount = 2,
            blockedCount = 1,
            waitMs = 10,
            cssBytes = 64,
            contentFound = true,
            timedOut = false,
            rootFontSize = "16px; background:red",
            contentId = "sbo-rt-content",
            contentClass = "a\" onclick=\"x",
            htmlClass = "",
            bodyClass = "",
            ancestors = listOf(CapturedAncestor(tag = "main", id = "m1", cls = "wrap"))
        )

        val doc = OriginalLayoutDialog.buildDocument(chapter, style)
        assertTrue(doc.contains("<\\/style>"))
        assertFalse(doc.contains("</style><script>"))
        assertFalse(doc.contains("background:red"))
        assertTrue(doc.contains("href=\"https://cdn.example/a.css?x=1&amp;y=2\" media=\"print\""))
        assertTrue(doc.contains("<style media=\"screen\">"))
        assertTrue(doc.contains("class=\"a&quot; onclick=&quot;x\""))
        assertTrue(doc.contains("form-action 'none'; base-uri 'none'"))
        val firstInline = doc.indexOf("p { color: red; }")
        val linkIdx = doc.indexOf("cdn.example/a.css")
        val secondInline = doc.indexOf(".b { font-weight: bold; }")
        assertTrue(firstInline in 1 until linkIdx && linkIdx < secondInline)
    }

    @Test
    fun `buildDocument handles null style cleanly`() {
        val chapter = CachedChapter(
            url = "https://learning.oreilly.com/library/view/test/9780000000001/ch01.html",
            title = "Ch 1",
            html = "<p>Body</p>",
            prevUrl = "",
            nextUrl = ""
        )
        val doc = OriginalLayoutDialog.buildDocument(chapter, null)
        assertTrue(doc.contains("id=\"sbo-rt-content\""))
        assertTrue(doc.contains("<p>Body</p>"))
        assertTrue(doc.contains("default-src 'none'"))
    }
}
