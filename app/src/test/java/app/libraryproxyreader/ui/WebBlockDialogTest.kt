package app.libraryproxyreader.ui

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebBlockDialogTest {
    private fun document(mathHead: String) =
        WebBlockDialog.buildDocument("<table></table>", "#000000", "#FFFFFF", "#333333", "#111111", mathHead)

    @Test
    fun `documents without math load no scripts`() {
        assertFalse(document("").contains("<script"))
    }

    @Test
    fun `math documents only allow the bundled scripts`() {
        val doc = document(WebBlockDialog.buildMathHead("abc"))
        assertTrue(doc.contains("script-src 'nonce-abc';"))
        assertTrue(doc.indexOf("Content-Security-Policy") < doc.indexOf("<script"))
        assertFalse(Regex("""<script(?! nonce="abc")""").containsMatchIn(doc))
        // JavaScript must receive '\\(' for a literal \( delimiter.
        assertTrue(doc.contains("""left: '\\(', right: '\\)'"""))
    }

    @Test
    fun `every bundled file the document needs exists`() {
        val dir = File("src/main/assets/katex")
        val names = Regex("""/katex/([\w.-]+\.(?:js|css))""").findAll(WebBlockDialog.buildMathHead("abc"))
            .map { it.groupValues[1] }.toList()
        assertTrue(names.size == 3 && names.all { File(dir, it).exists() })
        val fonts = Regex("""fonts/[\w-]+\.woff2""").findAll(File(dir, "katex.min.css").readText()).map { it.value }.toSet()
        assertTrue(fonts.isNotEmpty() && fonts.all { File(dir, it).exists() })
    }
}
