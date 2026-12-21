package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterHtmlParserTest {

    private val baseUrl = "https://learning.oreilly.com/library/view/sample-book/9781098119058/ch01.html"

    @Test
    fun `parses headings paragraphs code images and complex web blocks`() {
        val html = """
            <section id="sec-intro">
              <h1 id="title-1">Introduction</h1>
              <p>Hello <strong>world</strong> with <a href="#fn-1">[1]</a>.</p>
              <pre class="language-kotlin"><code>fun main() = println("hi")</code></pre>
              <figure id="fig-1">
                <img src="images/arch.png" alt="Architecture" />
                <figcaption>Figure 1. Overview</figcaption>
              </figure>
              <table id="tbl-1"><tr><th>A</th><th>B</th></tr><tr><td>1</td><td>2</td></tr></table>
              <svg width="10" height="10"><circle cx="5" cy="5" r="4"/></svg>
              <math><mi>x</mi><mo>=</mo><mn>1</mn></math>
              <div class="note"><p id="fn-1">A helpful footnote.</p></div>
            </section>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 1", html)

        assertTrue(blocks[0] is ReaderBlock.ChapterMarker)
        val h1 = blocks[1] as ReaderBlock.Heading
        assertEquals(1, h1.level)
        assertTrue("sec-intro" in h1.anchorIds || "title-1" in h1.anchorIds)

        assertTrue(blocks[2] is ReaderBlock.Paragraph)

        val code = blocks[3] as ReaderBlock.CodeBlock
        assertEquals("KOTLIN", code.language)
        assertEquals("fun main() = println(\"hi\")", code.code)

        val img = blocks[4] as ReaderBlock.ImageBlock
        assertEquals(
            "https://learning.oreilly.com/library/view/sample-book/9781098119058/images/arch.png",
            img.imageUrl
        )
        assertEquals("Architecture", img.alt)
        assertEquals("Figure 1. Overview", img.captionHtml)

        val table = blocks[5] as ReaderBlock.WebBlock
        assertEquals(WebBlockKind.TABLE, table.kind)
        assertTrue("tbl-1" in table.anchorIds)

        val svg = blocks[6] as ReaderBlock.WebBlock
        assertEquals(WebBlockKind.SVG, svg.kind)

        val math = blocks[7] as ReaderBlock.WebBlock
        assertEquals(WebBlockKind.MATH, math.kind)

        val callout = blocks[8] as ReaderBlock.Callout
        assertEquals("Note", callout.label)
        assertTrue("fn-1" in callout.anchorIds)
    }

    @Test
    fun `resolves relative and root-relative URLs`() {
        assertEquals(
            "https://learning.oreilly.com/library/view/sample-book/9781098119058/ch02.html",
            ChapterHtmlParser.resolveUrl(baseUrl, "ch02.html")
        )
        assertEquals(
            "https://learning.oreilly.com/api/v1/asset.png",
            ChapterHtmlParser.resolveUrl(baseUrl, "/api/v1/asset.png")
        )
    }

    @Test
    fun `preserves original text alignment from style attr and class`() {
        val html = """
            <h2 style="text-align: center">Centered Heading</h2>
            <p align="right">Right Attribution</p>
            <p class="text-justify">Justified prose.</p>
            <div style="text-align: center">
              <p>Inherited centered line.</p>
              <p style="text-align: left">Overridden left line.</p>
            </div>
            <blockquote class="center">Centered epigraph</blockquote>
            <p>Default alignment paragraph.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 1", html, includeChapterMarker = false)

        assertEquals(BlockTextAlign.CENTER, (blocks[0] as ReaderBlock.Heading).textAlign)
        assertEquals(BlockTextAlign.END, (blocks[1] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.JUSTIFY, (blocks[2] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.CENTER, (blocks[3] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.START, (blocks[4] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.CENTER, (blocks[5] as ReaderBlock.Quote).textAlign)
        assertEquals(null, (blocks[6] as ReaderBlock.Paragraph).textAlign)
    }

    @Test
    fun `decodes soft hyphen entities`() {
        assertEquals("hy\u00ADphen\u00ADa\u00ADtion", ChapterHtmlParser.decodeHtmlEntities("hy&shy;phen&shy;a&shy;tion"))
    }

    @Test
    fun `preserves computed data-oreilly-align over inline style class and align attr`() {
        val html = """
            <p class="epig" data-oreilly-align="right">Computed right attribution.</p>
            <p data-oreilly-align="justify">Computed justified body.</p>
            <div data-oreilly-align="center">
              <p>Inherited centered line.</p>
              <p data-oreilly-align="left">Explicit left override.</p>
            </div>
            <p class="center" align="center" data-oreilly-align="left" style="text-align: center">Computed wins.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 1", html, includeChapterMarker = false)

        assertEquals(BlockTextAlign.END, (blocks[0] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.JUSTIFY, (blocks[1] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.CENTER, (blocks[2] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.START, (blocks[3] as ReaderBlock.Paragraph).textAlign)
        assertEquals(BlockTextAlign.START, (blocks[4] as ReaderBlock.Paragraph).textAlign)
    }
}
