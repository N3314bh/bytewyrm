package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TexMathTest {
    private val url = "https://learning.oreilly.com/library/view/book/9781234567890/ch01.html"

    private fun parse(html: String) = ChapterHtmlParser.parse(url, "", html, includeChapterMarker = false)

    @Test
    fun `simple formulas become text`() {
        assertEquals("x<sup>2</sup> + y<sup>2</sup> = r<sup>2</sup>", TexMath.toHtml("x^2 + y^{2}=r^2"))
        assertEquals("α ≤ β<sub>i</sub>", TexMath.toHtml("""\alpha \leq \beta_i"""))
        assertEquals("1/2", TexMath.toHtml("""\frac{1}{2}"""))
        assertEquals("(a + b)/(√(c + d))", TexMath.toPlainText("""\frac{a+b}{\sqrt{c+d}}"""))
        assertEquals("O(n log n)", TexMath.toHtml("""O(n \log n)"""))
        assertEquals("−(log p)", TexMath.toHtml("""-(\log p)"""))
        assertEquals("x ∈ ℝ<sup>n</sup>", TexMath.toHtml("""x \in \mathbb{R}^n"""))
        assertEquals("P(A | B)", TexMath.toHtml("""P\left(A \mid B\right)"""))
        assertEquals("10⁻³", TexMath.toPlainText("10^{-3}"))
        assertEquals("x = −1", TexMath.toHtml("x = -1"))
        assertEquals("95%", TexMath.toHtml("""95\%"""))
        assertEquals("a &lt; b", TexMath.toHtml("a < b"))
        assertEquals("true positives", TexMath.toHtml("""\text{true positives}"""))
    }

    @Test
    fun `formulas it cannot write faithfully are refused`() {
        for (tex in listOf("""\begin{bmatrix}1 & 2\end{bmatrix}""", """\unknown{x}""", "{x", "x}", "x^", """a \\ b""")) {
            assertNull(tex, TexMath.toHtml(tex))
        }
        assertNull(TexMath.toHtml("{".repeat(5000) + "x" + "}".repeat(5000)))
    }

    @Test
    fun `inline math stays in its paragraph`() {
        val blocks = parse("""<p>Let <span data-type="tex">\(a &lt; \beta\)</span> hold.</p>""")
        assertEquals(1, blocks.size)
        val html = (blocks[0] as ReaderBlock.Paragraph).html
        assertTrue(html, html.contains("a &lt; β"))
        assertFalse(html, html.contains("\\"))
    }

    @Test
    fun `display math becomes an equation card with a readable preview`() {
        val blocks = parse("""<p>So</p><div data-type="equation">\[ E = mc^2 \]</div><p>Done</p>""")
        assertEquals(3, blocks.size)
        val card = blocks[1] as ReaderBlock.WebBlock
        assertEquals(WebBlockKind.MATH, card.kind)
        assertEquals("E = mc²", card.previewLabel)
        assertEquals("""<div>\[ E = mc^2 \]</div>""", card.rawHtml)
        assertTrue(TexMath.containsTex(card.rawHtml))
    }

    @Test
    fun `tables keep their source and get a readable preview`() {
        val card = parse("""<table><tr><td>\(\alpha^2\)</td><td>5</td></tr></table>""")[0] as ReaderBlock.WebBlock
        assertEquals("α² 5", card.previewLabel)
        assertTrue(card.rawHtml.contains("""\(\alpha^2\)"""))
        assertTrue(TexMath.containsTex(card.rawHtml))
    }

    @Test
    fun `code regular expressions shell variables and attributes are left alone`() {
        for (html in listOf(
            """<pre>grep "\(x\)" file</pre>""",
            """<p>Use <code>\(x\)</code> here</p>""",
            """<p>Match \(\d+\) digits</p>""",
            """<p>The ${'$'}${'$'} and ${'$'}${'$'} variables</p>""",
            """<p>A <a href="x?q=\(y\)">link</a></p>"""
        )) {
            assertEquals(html, TexMath.prepareHtml(html))
        }
        assertFalse(TexMath.containsTex("""<td>\(\d+\)</td>"""))
        assertFalse(TexMath.containsTex("<td>plain</td>"))
    }

    @Test
    fun `mathml still uses its own markup`() {
        val card = parse("<p><math><mi>x</mi></math></p>")[0] as ReaderBlock.WebBlock
        assertEquals("<math><mi>x</mi></math>", card.rawHtml)
    }
}
