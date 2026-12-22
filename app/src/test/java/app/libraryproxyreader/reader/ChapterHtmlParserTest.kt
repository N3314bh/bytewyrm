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

    @Test
    fun `extracts legacy anchor name attributes`() {
        val html = """
            <a name="legacy-top"></a>
            <h2>Section One</h2>
            <p><a name="inline-anchor"></a>Some body text.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 1", html, includeChapterMarker = false)

        val heading = blocks[0] as ReaderBlock.Heading
        assertTrue("legacy-top" in heading.anchorIds)
        val paragraph = blocks[1] as ReaderBlock.Paragraph
        assertTrue("inline-anchor" in paragraph.anchorIds)
    }

    @Test
    fun `preserves anchor from empty paragraph and ignores data-id and data-name`() {
        val html = """
            <p><a name="empty-p-anchor"></a></p>
            <h2 data-id="fake-id" data-name="fake-name">Next Heading</h2>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 1", html, includeChapterMarker = false)

        val heading = blocks[0] as ReaderBlock.Heading
        assertTrue("empty-p-anchor" in heading.anchorIds)
        assertTrue("fake-id" !in heading.anchorIds)
        assertTrue("fake-name" !in heading.anchorIds)
    }

    @Test
    fun `flags footnote paragraphs while preserving anchors`() {
        val html = """
            <p class="noindent">Kayak problem.<sup><a id="fn4_2a" href="ch04.xhtml#fn4_2">2</a></sup></p>
            <p class="footnote"><a id="fn4_2" href="ch04.xhtml#fn4_2a">2</a> It turns out this isn’t exactly true.</p>
            <p role="doc-footnote" id="fn-role">Role-based footnote.</p>
            <p epub:type="footnote" id="fn-epub">EPUB footnote.</p>
            <p class="footnote-ref">Regular paragraph referencing a footnote.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 4", html, includeChapterMarker = false)

        val body = blocks[0] as ReaderBlock.Paragraph
        assertEquals(false, body.isFootnote)
        assertTrue("fn4_2a" in body.anchorIds)

        val fnClass = blocks[1] as ReaderBlock.Paragraph
        assertEquals(true, fnClass.isFootnote)
        assertTrue("fn4_2" in fnClass.anchorIds)

        assertEquals(true, (blocks[2] as ReaderBlock.Paragraph).isFootnote)
        assertEquals(true, (blocks[3] as ReaderBlock.Paragraph).isFootnote)
        assertEquals(false, (blocks[4] as ReaderBlock.Paragraph).isFootnote)
    }

    @Test
    fun `propagates footnote flag from data-type wrapper containers and mixed content`() {
        val html = """
            <div data-type="footnotes">
              <p data-type="footnote" id="fn-dt">HTMLBook footnote.</p>
            </div>
            <aside epub:type="footnote"><p id="fn-aside">Aside footnote.</p></aside>
            <section role="doc-endnotes"><p id="fn-end">Endnote text.</p></section>
            <p class="footnote">Footnote with <img src="images/icon.png" alt="icon" /> trailing text.</p>
            <p>Normal paragraph after footnotes.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 4", html, includeChapterMarker = false)

        val dt = blocks[0] as ReaderBlock.Paragraph
        assertEquals(true, dt.isFootnote)
        assertTrue("fn-dt" in dt.anchorIds)

        val aside = blocks[1] as ReaderBlock.Paragraph
        assertEquals(true, aside.isFootnote)
        assertTrue("fn-aside" in aside.anchorIds)

        val endnote = blocks[2] as ReaderBlock.Paragraph
        assertEquals(true, endnote.isFootnote)
        assertTrue("fn-end" in endnote.anchorIds)

        assertEquals(true, (blocks[3] as ReaderBlock.Paragraph).isFootnote)
        assertTrue(blocks[4] is ReaderBlock.ImageBlock)
        assertEquals(true, (blocks[5] as ReaderBlock.Paragraph).isFootnote)

        assertEquals(false, (blocks[6] as ReaderBlock.Paragraph).isFootnote)
    }

    @Test
    fun `deduplicates chapter title heading when prefix punctuation differs`() {
        val html = """
            <h1 id="ch12-title">Chapter 12 DIY Usability Testing</h1>
            <p>This chapter walks you through the process.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 12. DIY Usability Testing", html)

        assertEquals(2, blocks.size)
        val marker = blocks[0] as ReaderBlock.ChapterMarker
        assertEquals("Chapter 12. DIY Usability Testing", marker.title)
        assertTrue("ch12-title" in marker.anchorIds)
        assertTrue(blocks[1] is ReaderBlock.Paragraph)
    }

    @Test
    fun `keeps first heading when chapter title does not match`() {
        val html = """
            <h1 id="intro">Overview</h1>
            <p>Some content.</p>
        """.trimIndent()

        val blocks = ChapterHtmlParser.parse(baseUrl, "Chapter 12. DIY Usability Testing", html)

        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is ReaderBlock.ChapterMarker)
        assertTrue(blocks[1] is ReaderBlock.Heading)
        assertTrue(blocks[2] is ReaderBlock.Paragraph)
    }

    private fun body(html: String): List<ReaderBlock> =
        ChapterHtmlParser.parse(baseUrl, "", html, includeChapterMarker = false)

    @Test
    fun `inline code kbd and samp become monospace tt tags`() {
        val p = body("""<p>Run <code class="x">ls</code>, <kbd>Esc</kbd>, <samp>ok</samp>.</p>""").single()
        assertEquals("Run <tt>ls</tt>, <tt>Esc</tt>, <tt>ok</tt>.", (p as ReaderBlock.Paragraph).html)
    }

    @Test
    fun `br inside pre keeps line breaks without doubling`() {
        val code = body("<pre>a<br/>b<br>\nc</pre>").single() as ReaderBlock.CodeBlock
        assertEquals("a\nb\nc", code.code)
    }

    @Test
    fun `entities are decoded exactly once`() {
        assertEquals("&lt; &#39; < A 😀 &bogus;",
            ChapterHtmlParser.decodeHtmlEntities("&amp;lt; &amp;#39; &lt; &#x41; &#128512; &bogus;"))
    }

    @Test
    fun `code inside a list item keeps its lines and the item keeps one bullet`() {
        val blocks = body("<ul><li><p>First</p><pre>x = 1\ny = 2</pre><p>After</p></li></ul>")
        val first = blocks[0] as ReaderBlock.ListItem
        assertEquals("•" to "First", first.bullet to first.html)
        assertEquals("x = 1\ny = 2", (blocks[1] as ReaderBlock.CodeBlock).code)
        assertEquals("", (blocks[2] as ReaderBlock.ListItem).bullet)
        assertEquals(3, blocks.size)
    }

    @Test
    fun `image only list item keeps its bullet and image`() {
        val blocks = body("""<ol><li id="step"><img src="a.png"/></li></ol>""")
        assertEquals("1.", (blocks[0] as ReaderBlock.ListItem).bullet)
        assertTrue("step" in blocks[0].anchorIds)
        assertTrue(blocks[1] is ReaderBlock.ImageBlock)
    }

    @Test
    fun `ordered lists honour start and value`() {
        val bullets = body("""<ol start="4"><li>a</li><li value="9">b</li><li>c</li></ol>""")
            .map { (it as ReaderBlock.ListItem).bullet }
        assertEquals(listOf("4.", "9.", "10."), bullets)
    }

    @Test
    fun `code inside a blockquote stays a code block`() {
        val blocks = body("<blockquote><p>Said</p><pre>a\nb</pre></blockquote>")
        assertTrue(blocks[0] is ReaderBlock.Quote)
        assertEquals("a\nb", (blocks[1] as ReaderBlock.CodeBlock).code)
    }

    @Test
    fun `data-type marks a callout`() {
        val block = body("""<div data-type="warning"><p>Careful</p></div>""").single()
        assertEquals("Warning", (block as ReaderBlock.Callout).label)
    }

    @Test
    fun `figure keeps every image and captions the last`() {
        val images = body("""<figure id="f"><img src="a.png"/><img src="b.png"/><figcaption>Both</figcaption></figure>""")
            .map { it as ReaderBlock.ImageBlock }
        assertEquals(listOf("", "Both"), images.map { it.captionHtml })
        assertTrue("f" in images[0].anchorIds)
    }

    @Test
    fun `htmlbook h6 is treated as the figure caption`() {
        val image = body("""<figure><div class="figure"><img src="a.png"/><h6>Figure 1-1. Flow</h6></div></figure>""")
            .single() as ReaderBlock.ImageBlock
        assertEquals("Figure 1-1. Flow", image.captionHtml)
    }

    @Test
    fun `svg image files open as diagrams instead of vanishing`() {
        val blocks = body("""<figure><img src="d.svg?v=2" alt="Flow"/><figcaption>Cap</figcaption></figure>""")
        val web = blocks[0] as ReaderBlock.WebBlock
        assertEquals(WebBlockKind.SVG, web.kind)
        assertTrue(web.rawHtml.contains("/9781098119058/d.svg?v=2"))
        assertEquals("Cap", (blocks[1] as ReaderBlock.Paragraph).html)
    }

    @Test
    fun `callout drops a title that repeats its label but keeps a custom one`() {
        val same = body("""<div data-type="note"><h6>Note</h6><p>Text</p></div>""").single()
        assertEquals("Text", (same as ReaderBlock.Callout).html)
        val custom = body("""<div data-type="note"><h6>On caching</h6><p>Text</p></div>""").single()
        assertTrue("On caching" in (custom as ReaderBlock.Callout).html)
    }

    @Test
    fun `numbered steps inside a callout keep their numbers and frame`() {
        val block = body("""<div data-type="tip"><p>Do:</p><ol start="3"><li>a</li><li>b</li></ol></div>""")
            .single() as ReaderBlock.Callout
        assertEquals("Do:<br><br>3. a<br>4. b", block.html)
    }

    @Test
    fun `blockquote keeps trailing and empty anchors`() {
        val trailing = body("""<blockquote><p>a</p><pre>x</pre><span id="end"></span></blockquote>""")
        assertTrue("end" in trailing.last().anchorIds)
        val empty = body("""<blockquote id="q"><img src="data:image/svg+xml,x"/></blockquote><p>next</p>""")
        assertTrue("q" in empty.single().anchorIds)
    }

    @Test
    fun `list item starting with a captioned figure keeps the bullet on top`() {
        val blocks = body("""<ol><li><figure><img src="a.svg"/><figcaption>Cap</figcaption></figure><p>Do it</p></li></ol>""")
        assertEquals("1." to "", (blocks[0] as ReaderBlock.ListItem).let { it.bullet to it.html })
        assertTrue(blocks[1] is ReaderBlock.WebBlock)
    }

    @Test
    fun `nested figures keep their own captions`() {
        val blocks = body(
            """<figure><figure><img src="a.png"/><figcaption>A</figcaption></figure>""" +
                """<figure><img src="b.png"/><figcaption>B</figcaption></figure><figcaption>Both</figcaption></figure>"""
        )
        assertEquals(listOf("A", "B"), blocks.filterIsInstance<ReaderBlock.ImageBlock>().map { it.captionHtml })
        assertEquals("Both", (blocks.last() as ReaderBlock.Paragraph).html)
    }

    @Test
    fun `list items the publisher shows without markers get no number`() {
        val blocks = ChapterHtmlParser.parse(
            chapterUrl = "https://learning.oreilly.com/library/view/b/1/contents.xhtml",
            chapterTitle = "",
            rawHtml = "<ol class=\"toc\"><li data-oreilly-marker=\"none\"><a href=\"a.xhtml\">A</a></li></ol>" +
                "<ol><li>B</li></ol>",
            includeChapterMarker = false
        )
        val bullets = blocks.filterIsInstance<ReaderBlock.ListItem>().map { it.bullet }
        org.junit.Assert.assertEquals(listOf("", "1."), bullets)
    }

    @Test
    fun `unnumbered entry keeps the publisher layout and malformed values are ignored`() {
        val blocks = ChapterHtmlParser.parse(
            chapterUrl = "https://learning.oreilly.com/library/view/b/1/contents.xhtml",
            chapterTitle = "",
            rawHtml = "<ol><li data-oreilly-marker=\"none\" data-oreilly-box=\"1.350,-1.350,0.750,0.000,0.000,1,0,,\">A</li>" +
                "<li data-oreilly-marker=\"none\" data-oreilly-box=\"bad\">B</li></ol>",
            includeChapterMarker = false
        )
        val layouts = blocks.filterIsInstance<ReaderBlock.ListItem>().map { it.layout }
        org.junit.Assert.assertEquals(1.35f, layouts[0]!!.marginLeft, 0.001f)
        org.junit.Assert.assertEquals(-1.35f, layouts[0]!!.textIndent, 0.001f)
        org.junit.Assert.assertTrue(layouts[0]!!.isSans)
        org.junit.Assert.assertNull(layouts[1])
    }

    @Test
    fun `continuation rows keep the marker column and hidden entries do not`() {
        val blocks = ChapterHtmlParser.parse(
            chapterUrl = "https://learning.oreilly.com/library/view/b/1/ch01.xhtml",
            chapterTitle = "",
            rawHtml = "<ol><li><p>Step</p><pre>x</pre><p>More</p></li>" +
                "<li data-oreilly-marker=\"none\"><pre>y</pre></li></ol>",
            includeChapterMarker = false
        )
        val rows = blocks.filterIsInstance<ReaderBlock.ListItem>()
        org.junit.Assert.assertEquals(listOf("1.", ""), rows.map { it.bullet })
        org.junit.Assert.assertTrue(rows.none { it.hidesMarker })
    }
}
