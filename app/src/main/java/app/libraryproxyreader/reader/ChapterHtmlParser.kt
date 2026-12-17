package app.libraryproxyreader.reader

/**
 * Lightweight, pure-Kotlin HTML-to-ReaderBlock parser for O'Reilly chapters.
 * Produces native blocks for prose, headings, lists, quotes, callouts, code blocks,
 * and images, while isolating complex <table>, <svg>, and <math> elements into
 * on-demand WebBlock cards.
 */
object ChapterHtmlParser {

    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr"
    )
    private val SKIP_TAGS = setOf("script", "style", "noscript", "template")
    private val CALLOUT_CLASSES = listOf("note", "tip", "warning", "caution", "important", "sidebar", "admonition")
    private val ID_ATTR_REGEX = Regex("""\bid\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val CLASS_ATTR_REGEX = Regex("""\bclass\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val STYLE_ATTR_REGEX = Regex("""\bstyle\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val DATA_ALIGN_ATTR_REGEX = Regex("""\bdata-oreilly-align\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val ALIGN_ATTR_REGEX = Regex("""\balign\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val TEXT_ALIGN_CSS_REGEX = Regex("""(?:^|;)\s*text-align\s*:\s*([a-z-]+)""", RegexOption.IGNORE_CASE)
    private val SRC_ATTR_REGEX = Regex("""\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val SRCSET_ATTR_REGEX = Regex("""\bsrcset\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val DATA_SRC_ATTR_REGEX = Regex("""\bdata-src\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val DATA_SRCSET_ATTR_REGEX = Regex("""\bdata-srcset\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val DATA_ORIGINAL_ATTR_REGEX = Regex("""\bdata-original\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val ALT_ATTR_REGEX = Regex("""\balt\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val TAG_REGEX = Regex("""<[^>]*>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun cleanChapterTitle(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val beforePipe = trimmed.substringBefore(" | ").trim()
        return if (beforePipe.isNotBlank()) beforePipe else trimmed
    }

    fun parse(
        chapterUrl: String,
        chapterTitle: String,
        rawHtml: String,
        includeChapterMarker: Boolean = true
    ): List<ReaderBlock> {
        val blocks = mutableListOf<ReaderBlock>()
        val displayTitle = cleanChapterTitle(chapterTitle)
        if (includeChapterMarker && displayTitle.isNotBlank()) {
            blocks.add(ReaderBlock.ChapterMarker(chapterUrl, displayTitle))
        }
        val clean = rawHtml.trim()
        if (clean.isEmpty()) return blocks

        val cursor = HtmlCursor(clean)
        parseContainer(cursor, chapterUrl, blocks, mutableSetOf(), listDepth = 0, listOrdered = false, listCounter = intArrayOf(0))
        deduplicateChapterTitleHeading(blocks)
        return blocks
    }

    /**
     * Chapters normally render a native [ReaderBlock.ChapterMarker] header above the body,
     * while the source HTML also begins with an <h1>/<h2> repeating the exact same title.
     * Drop that redundant heading and merge its anchor IDs onto the ChapterMarker so
     * anchor jumps still land at the top of the chapter.
     */
    private fun deduplicateChapterTitleHeading(blocks: MutableList<ReaderBlock>) {
        if (blocks.size < 2) return
        val marker = blocks[0] as? ReaderBlock.ChapterMarker ?: return
        val markerNorm = normalizeTitleForComparison(marker.title)
        if (markerNorm.isBlank()) return

        var firstContentIdx = 1
        while (firstContentIdx < blocks.size && blocks[firstContentIdx] is ReaderBlock.Divider) {
            firstContentIdx++
        }
        val firstHeading = blocks.getOrNull(firstContentIdx) as? ReaderBlock.Heading ?: return
        val headingNorm = normalizeTitleForComparison(firstHeading.html)
        if (headingNorm.isBlank()) return

        if (titlesMatch(markerNorm, headingNorm)) {
            blocks[0] = marker.copy(anchorIds = marker.anchorIds + firstHeading.anchorIds)
            blocks.removeAt(firstContentIdx)
        }
    }

    private fun normalizeTitleForComparison(raw: String): String {
        val cleaned = cleanChapterTitle(raw)
        val plain = decodeHtmlEntities(TAG_REGEX.replace(cleaned, " "))
        return WHITESPACE_REGEX.replace(plain, " ").trim().lowercase()
    }

    private fun stripChapterPrefix(norm: String): String {
        return norm
            .replace(Regex("""^(?:chapter|section|appendix|part)\s+[0-9ivx]+(?:\.[0-9]+)*\s*[:.\-–—]\s*"""), "")
            .replace(Regex("""^[0-9]+(?:\.[0-9]+)*\s*[:.\-–—]\s*"""), "")
            .trim()
    }

    private fun titlesMatch(a: String, b: String): Boolean {
        if (a == b) return true
        val strippedA = stripChapterPrefix(a)
        val strippedB = stripChapterPrefix(b)
        return strippedA.isNotBlank() && strippedA == strippedB
    }

    private fun parseContainer(
        cursor: HtmlCursor,
        chapterUrl: String,
        out: MutableList<ReaderBlock>,
        pendingAnchors: MutableSet<String>,
        listDepth: Int,
        listOrdered: Boolean,
        listCounter: IntArray,
        stopTag: String? = null,
        inheritedAlign: BlockTextAlign? = null
    ) {
        val inlineBuf = StringBuilder()

        fun flushInlineParagraph() {
            val content = normalizeInlineHtml(inlineBuf.toString())
            inlineBuf.clear()
            if (hasVisibleText(content)) {
                val anchors = pendingAnchors.toSet()
                pendingAnchors.clear()
                out.add(ReaderBlock.Paragraph(chapterUrl, content, anchors, inheritedAlign))
            }
        }

        while (!cursor.isAtEnd()) {
            val lt = cursor.text.indexOf('<', cursor.pos)
            if (lt < 0) {
                inlineBuf.append(cursor.text, cursor.pos, cursor.text.length)
                cursor.pos = cursor.text.length
                break
            }
            if (lt > cursor.pos) {
                inlineBuf.append(cursor.text, cursor.pos, lt)
                cursor.pos = lt
            }

            if (cursor.startsWith("<!--")) {
                val endComment = cursor.text.indexOf("-->", cursor.pos + 4)
                cursor.pos = if (endComment >= 0) endComment + 3 else cursor.text.length
                continue
            }

            val tag = cursor.readTag() ?: break
            val name = tag.name

            if (tag.isClosing) {
                if (stopTag != null && name == stopTag) {
                    flushInlineParagraph()
                    return
                }
                if (name in listOf("span", "a", "b", "strong", "i", "em", "code", "sup", "sub", "small", "mark", "abbr", "cite", "q", "del", "ins", "kbd", "samp", "var")) {
                    inlineBuf.append(tag.raw)
                }
                continue
            }

            if (name in SKIP_TAGS) {
                if (!tag.selfClosing) cursor.skipUntilClosing(name)
                continue
            }

            val tagId = extractAttr(tag.raw, ID_ATTR_REGEX)
            if (tagId.isNotBlank()) pendingAnchors.add(tagId)

            when {
                name == "br" -> inlineBuf.append("<br>")

                name == "hr" -> {
                    flushInlineParagraph()
                    out.add(ReaderBlock.Divider(chapterUrl, pendingAnchors.toSet()))
                    pendingAnchors.clear()
                }

                name == "table" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val full = tag.raw + inner + if (tag.selfClosing) "" else "</table>"
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    val preview = summarizeWebBlock(inner, "Tap to view formatted table")
                    out.add(ReaderBlock.WebBlock(chapterUrl, WebBlockKind.TABLE, preview, full, anchors))
                }

                name == "svg" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val full = tag.raw + inner + if (tag.selfClosing) "" else "</svg>"
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    out.add(ReaderBlock.WebBlock(chapterUrl, WebBlockKind.SVG, "Tap to view vector diagram", full, anchors))
                }

                name == "math" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val full = tag.raw + inner + if (tag.selfClosing) "" else "</math>"
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    val preview = summarizeWebBlock(inner, "Tap to view formatted equation")
                    out.add(ReaderBlock.WebBlock(chapterUrl, WebBlockKind.MATH, preview, full, anchors))
                }

                name == "img" -> {
                    flushInlineParagraph()
                    val rawSrc = pickBestImageSource(tag.raw)
                    val resolved = resolveUrl(chapterUrl, rawSrc)
                    val alt = decodeHtmlEntities(extractAttr(tag.raw, ALT_ATTR_REGEX))
                    if (resolved.isNotBlank() && !resolved.startsWith("data:image/svg")) {
                        val anchors = pendingAnchors.toSet()
                        pendingAnchors.clear()
                        out.add(ReaderBlock.ImageBlock(chapterUrl, resolved, alt, "", anchors))
                    }
                }

                name == "figure" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    handleFigure(chapterUrl, inner, anchors, out, extractTextAlign(tag.raw, inheritedAlign))
                }

                name in listOf("h1", "h2", "h3", "h4", "h5", "h6") -> {
                    flushInlineParagraph()
                    val level = name.substring(1).toIntOrNull() ?: 2
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val content = normalizeInlineHtml(inner)
                    if (hasVisibleText(content)) {
                        val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                        pendingAnchors.clear()
                        out.add(
                            ReaderBlock.Heading(
                                chapterUrl,
                                level,
                                content,
                                anchors,
                                extractTextAlign(tag.raw, inheritedAlign)
                            )
                        )
                    }
                }

                name == "pre" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val codeText = decodeHtmlEntities(TAG_REGEX.replace(inner, "")).trimEnd('\n')
                    if (codeText.isNotBlank()) {
                        val lang = extractCodeLanguage(tag.raw, inner)
                        val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                        pendingAnchors.clear()
                        out.add(ReaderBlock.CodeBlock(chapterUrl, codeText, lang, anchors))
                    }
                }

                name == "blockquote" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val content = normalizeBlockTextHtml(inner)
                    if (hasVisibleText(content)) {
                        val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                        pendingAnchors.clear()
                        out.add(
                            ReaderBlock.Quote(
                                chapterUrl,
                                content,
                                anchors,
                                extractTextAlign(tag.raw, inheritedAlign)
                            )
                        )
                    }
                }

                name == "p" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    handleParagraphContent(chapterUrl, inner, anchors, out, extractTextAlign(tag.raw, inheritedAlign))
                }

                name == "ul" || name == "ol" -> {
                    flushInlineParagraph()
                    if (!tag.selfClosing) {
                        parseContainer(
                            cursor = cursor,
                            chapterUrl = chapterUrl,
                            out = out,
                            pendingAnchors = pendingAnchors,
                            listDepth = listDepth + 1,
                            listOrdered = name == "ol",
                            listCounter = intArrayOf(0),
                            stopTag = name,
                            inheritedAlign = extractTextAlign(tag.raw, inheritedAlign)
                        )
                    }
                }

                name == "li" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    listCounter[0] += 1
                    val bullet = if (listOrdered) "${listCounter[0]}." else "•"
                    val indent = (listDepth - 1).coerceAtLeast(0)
                    handleListItem(chapterUrl, bullet, indent, inner, anchors, out, extractTextAlign(tag.raw, inheritedAlign))
                }

                name in listOf("div", "section", "article", "aside", "main", "header", "footer", "nav", "figcaption", "dl", "dt", "dd") -> {
                    val cls = extractAttr(tag.raw, CLASS_ATTR_REGEX).lowercase()
                    val containerAlign = extractTextAlign(tag.raw, inheritedAlign)
                    val matchedCallout = if (name == "aside" || name == "div") {
                        CALLOUT_CLASSES.firstOrNull { c ->
                            cls.split(WHITESPACE_REGEX).any { it == c || it.startsWith("$c-") }
                        }
                    } else null

                    if (matchedCallout != null && !tag.selfClosing) {
                        flushInlineParagraph()
                        val inner = cursor.readInnerHtml(name)
                        if (containsComplexElement(inner)) {
                            val nested = HtmlCursor(inner)
                            parseContainer(
                                nested, chapterUrl, out, pendingAnchors, listDepth, listOrdered, listCounter,
                                inheritedAlign = containerAlign
                            )
                        } else {
                            val content = normalizeBlockTextHtml(inner)
                            if (hasVisibleText(content)) {
                                val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                                pendingAnchors.clear()
                                val label = matchedCallout.replaceFirstChar { it.uppercase() }
                                out.add(ReaderBlock.Callout(chapterUrl, label, content, anchors, containerAlign))
                            }
                        }
                    } else if (!tag.selfClosing) {
                        flushInlineParagraph()
                        parseContainer(
                            cursor, chapterUrl, out, pendingAnchors, listDepth, listOrdered, listCounter,
                            stopTag = name,
                            inheritedAlign = containerAlign
                        )
                    }
                }

                else -> {
                    if (name in listOf("span", "a", "b", "strong", "i", "em", "code", "sup", "sub", "small", "mark", "abbr", "cite", "q", "del", "ins", "kbd", "samp", "var")) {
                        inlineBuf.append(tag.raw)
                    }
                }
            }
        }
        flushInlineParagraph()
    }

    private fun handleFigure(
        chapterUrl: String,
        inner: String,
        anchors: Set<String>,
        out: MutableList<ReaderBlock>,
        inheritedAlign: BlockTextAlign? = null
    ) {
        if (inner.contains("<table", true) || inner.contains("<svg", true) || inner.contains("<math", true)) {
            val nested = HtmlCursor(inner)
            val tempAnchors = anchors.toMutableSet()
            parseContainer(nested, chapterUrl, out, tempAnchors, 0, false, intArrayOf(0), inheritedAlign = inheritedAlign)
            return
        }
        val imgMatch = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE).find(inner)
        if (imgMatch != null) {
            val rawSrc = pickBestImageSource(imgMatch.value)
            val resolved = resolveUrl(chapterUrl, rawSrc)
            val alt = decodeHtmlEntities(extractAttr(imgMatch.value, ALT_ATTR_REGEX))
            val capMatch = Regex("""<figcaption\b[^>]*>([\s\S]*?)</figcaption>""", RegexOption.IGNORE_CASE).find(inner)
            val captionHtml = capMatch?.groupValues?.get(1)?.let { normalizeInlineHtml(it) }.orEmpty()
            if (resolved.isNotBlank()) {
                out.add(ReaderBlock.ImageBlock(chapterUrl, resolved, alt, captionHtml, anchors))
                return
            }
        }
        val nested = HtmlCursor(inner)
        val tempAnchors = anchors.toMutableSet()
        parseContainer(nested, chapterUrl, out, tempAnchors, 0, false, intArrayOf(0), inheritedAlign = inheritedAlign)
    }

    private fun handleParagraphContent(
        chapterUrl: String,
        inner: String,
        anchors: Set<String>,
        out: MutableList<ReaderBlock>,
        textAlign: BlockTextAlign? = null
    ) {
        if (inner.contains("<img", true) || inner.contains("<svg", true) ||
            inner.contains("<math", true) || inner.contains("<table", true)
        ) {
            val nested = HtmlCursor(inner)
            val tempAnchors = anchors.toMutableSet()
            parseContainer(nested, chapterUrl, out, tempAnchors, 0, false, intArrayOf(0), inheritedAlign = textAlign)
            return
        }
        val content = normalizeInlineHtml(inner)
        if (hasVisibleText(content)) {
            out.add(ReaderBlock.Paragraph(chapterUrl, content, anchors, textAlign))
        }
    }

    private fun handleListItem(
        chapterUrl: String,
        bullet: String,
        indent: Int,
        inner: String,
        anchors: Set<String>,
        out: MutableList<ReaderBlock>,
        textAlign: BlockTextAlign? = null
    ) {
        // Split off nested <ul>/<ol> if present so child items become indented ListItems.
        val nestedListIdx = Regex("""<(ul|ol)\b""", RegexOption.IGNORE_CASE).find(inner)?.range?.first
        val headHtml = if (nestedListIdx != null) inner.substring(0, nestedListIdx) else inner
        val tailHtml = if (nestedListIdx != null) inner.substring(nestedListIdx) else ""

        val cleaned = normalizeBlockTextHtml(headHtml)
        if (hasVisibleText(cleaned)) {
            out.add(ReaderBlock.ListItem(chapterUrl, bullet, indent, cleaned, anchors, textAlign))
        }
        if (tailHtml.isNotBlank()) {
            val nested = HtmlCursor(tailHtml)
            val tempAnchors = mutableSetOf<String>()
            parseContainer(nested, chapterUrl, out, tempAnchors, indent + 1, false, intArrayOf(0), inheritedAlign = textAlign)
        }
    }

    private fun containsComplexElement(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("<table") || lower.contains("<svg") ||
            lower.contains("<math") || lower.contains("<pre") || lower.contains("<img")
    }

    private fun normalizeInlineHtml(raw: String): String {
        val stripped = raw
            .replace(Regex("""<script\b[\s\S]*?</script>""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""<style\b[\s\S]*?</style>""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""[\r\n\t]+"""), " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return stripped
    }

    private fun normalizeBlockTextHtml(raw: String): String {
        return raw
            .replace(Regex("""</p\s*>""", RegexOption.IGNORE_CASE), "<br><br>")
            .replace(Regex("""<p\b[^>]*>""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""(<br\s*/?>\s*){3,}""", RegexOption.IGNORE_CASE), "<br><br>")
            .replace(Regex("""^(<br\s*/?>\s*)+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""(\s*<br\s*/?>)+$""", RegexOption.IGNORE_CASE), "")
            .let { normalizeInlineHtml(it) }
    }

    private fun hasVisibleText(html: String): Boolean {
        val text = decodeHtmlEntities(TAG_REGEX.replace(html, "")).trim()
        return text.isNotEmpty()
    }

    private fun summarizeWebBlock(inner: String, fallback: String): String {
        val text = decodeHtmlEntities(TAG_REGEX.replace(inner, " "))
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (text.isBlank()) return fallback
        return if (text.length > 90) text.take(87).trimEnd() + "…" else text
    }

    private fun extractCodeLanguage(preTag: String, inner: String): String {
        val codeTag = Regex("""<code\b[^>]*>""", RegexOption.IGNORE_CASE).find(inner)?.value.orEmpty()
        val cls = (extractAttr(codeTag, CLASS_ATTR_REGEX) + " " + extractAttr(preTag, CLASS_ATTR_REGEX)).lowercase()
        val match = Regex("""(?:language|lang)-([a-z0-9+#_-]+)""").find(cls)
        return match?.groupValues?.get(1)?.uppercase().orEmpty()
    }

    private fun pickBestImageSource(imgTag: String): String {
        val srcset = extractAttr(imgTag, SRCSET_ATTR_REGEX)
            .ifBlank { extractAttr(imgTag, DATA_SRCSET_ATTR_REGEX) }
        val fromSrcset = pickLargestSrcsetUrl(srcset)
        if (fromSrcset.isNotBlank()) return fromSrcset
        return extractAttr(imgTag, DATA_ORIGINAL_ATTR_REGEX)
            .ifBlank { extractAttr(imgTag, DATA_SRC_ATTR_REGEX) }
            .ifBlank { extractAttr(imgTag, SRC_ATTR_REGEX) }
    }

    private fun pickLargestSrcsetUrl(srcset: String): String {
        if (srcset.isBlank()) return ""
        var bestUrl = ""
        var bestScore = -1.0
        for (entry in srcset.split(',')) {
            val parts = entry.trim().split(WHITESPACE_REGEX).filter { it.isNotBlank() }
            if (parts.isEmpty()) continue
            val url = parts[0]
            val descriptor = parts.getOrNull(1)?.lowercase().orEmpty()
            val score = when {
                descriptor.endsWith("w") -> descriptor.removeSuffix("w").toDoubleOrNull() ?: 1.0
                descriptor.endsWith("x") -> (descriptor.removeSuffix("x").toDoubleOrNull() ?: 1.0) * 1000.0
                else -> 1.0
            }
            if (score >= bestScore) {
                bestScore = score
                bestUrl = url
            }
        }
        return bestUrl
    }

    private fun extractAttr(tag: String, regex: Regex): String {
        val m = regex.find(tag) ?: return ""
        return m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
    }

    private fun parseAlignValue(raw: String?): BlockTextAlign? = when (raw?.lowercase()?.trim()) {
        "center", "-webkit-center", "-moz-center" -> BlockTextAlign.CENTER
        "right", "end", "-webkit-right" -> BlockTextAlign.END
        "left", "start", "-webkit-left" -> BlockTextAlign.START
        "justify", "justify-all" -> BlockTextAlign.JUSTIFY
        else -> null
    }

    private fun extractTextAlign(tagRaw: String, inherited: BlockTextAlign?): BlockTextAlign? {
        // Computed alignment from the live DOM already reflects the full CSS cascade (including !important).
        parseAlignValue(extractAttr(tagRaw, DATA_ALIGN_ATTR_REGEX))?.let { return it }
        val style = extractAttr(tagRaw, STYLE_ATTR_REGEX)
        if (style.isNotBlank()) {
            parseAlignValue(TEXT_ALIGN_CSS_REGEX.find(style)?.groupValues?.get(1))?.let { return it }
        }
        parseAlignValue(extractAttr(tagRaw, ALIGN_ATTR_REGEX))?.let { return it }
        val cls = extractAttr(tagRaw, CLASS_ATTR_REGEX).lowercase()
        if (cls.isNotBlank()) {
            for (token in cls.split(WHITESPACE_REGEX)) {
                when (token) {
                    "center", "centered", "text-center", "align-center", "tx-center" -> return BlockTextAlign.CENTER
                    "right", "text-right", "align-right", "tx-right" -> return BlockTextAlign.END
                    "left", "text-left", "align-left", "tx-left" -> return BlockTextAlign.START
                    "justify", "justified", "text-justify", "align-justify", "tx-justify" -> return BlockTextAlign.JUSTIFY
                }
            }
        }
        return inherited
    }

    private fun extractAllIds(html: String): Set<String> {
        return ID_ATTR_REGEX.findAll(html)
            .mapNotNull { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } }
            .filter { it.isNotBlank() }
            .toSet()
    }

    fun resolveUrl(baseUrl: String, relative: String): String {
        val raw = decodeHtmlEntities(relative).trim()
        if (raw.isBlank()) return ""
        if (raw.startsWith("http://", true) || raw.startsWith("https://", true) || raw.startsWith("data:", true)) {
            return raw
        }
        val schemeEnd = baseUrl.indexOf("://")
        if (schemeEnd < 0) return raw
        val scheme = baseUrl.substring(0, schemeEnd)
        val pathStart = baseUrl.indexOf('/', schemeEnd + 3)
        val origin = if (pathStart >= 0) baseUrl.substring(0, pathStart) else baseUrl

        if (raw.startsWith("//")) return "$scheme:$raw"
        if (raw.startsWith("/")) return "$origin$raw"

        val baseWithoutQuery = baseUrl.substringBefore("#").substringBefore("?")
        val baseDir = baseWithoutQuery.substringBeforeLast('/', origin)
        return normalizeRelativePath("$baseDir/$raw", origin)
    }

    private fun normalizeRelativePath(fullUrl: String, origin: String): String {
        if (!fullUrl.startsWith(origin)) return fullUrl
        val pathAndSuffix = fullUrl.substring(origin.length)
        val qIdx = pathAndSuffix.indexOfAny(charArrayOf('?', '#'))
        val rawPath = if (qIdx >= 0) pathAndSuffix.substring(0, qIdx) else pathAndSuffix
        val suffix = if (qIdx >= 0) pathAndSuffix.substring(qIdx) else ""
        if (!rawPath.contains("/./") && !rawPath.contains("/../") && !rawPath.endsWith("/..")) {
            return fullUrl
        }
        val stack = ArrayDeque<String>()
        for (seg in rawPath.split('/')) {
            when (seg) {
                "", "." -> continue
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return "$origin/${stack.joinToString("/")}$suffix"
    }

    fun decodeHtmlEntities(input: String): String {
        if (!input.contains('&')) return input
        return input
            .replace("&nbsp;", " ")
            .replace("&shy;", "\u00AD")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
            .replace("&rsquo;", "’")
            .replace("&lsquo;", "‘")
            .replace("&rdquo;", "”")
            .replace("&ldquo;", "“")
            .let { s ->
                Regex("""&#(\d+);""").replace(s) { m ->
                    m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
                }
            }
            .let { s ->
                Regex("""&#x([0-9a-fA-F]+);""").replace(s) { m ->
                    m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
                }
            }
    }

    private data class HtmlTag(
        val raw: String,
        val name: String,
        val isClosing: Boolean,
        val selfClosing: Boolean
    )

    private class HtmlCursor(val text: String) {
        var pos = 0

        fun isAtEnd(): Boolean = pos >= text.length

        fun startsWith(prefix: String): Boolean = text.startsWith(prefix, pos)

        fun readTag(): HtmlTag? {
            if (pos >= text.length || text[pos] != '<') return null
            var i = pos + 1
            var quote: Char? = null
            while (i < text.length) {
                val c = text[i]
                if (quote != null) {
                    if (c == quote) quote = null
                } else {
                    if (c == '"' || c == '\'') quote = c
                    else if (c == '>') break
                }
                i++
            }
            if (i >= text.length) {
                pos = text.length
                return null
            }
            val raw = text.substring(pos, i + 1)
            pos = i + 1

            val inner = raw.substring(1, raw.length - 1).trim()
            if (inner.isEmpty() || inner.startsWith("!")) {
                return HtmlTag(raw, "!", isClosing = false, selfClosing = true)
            }
            val isClosing = inner.startsWith("/")
            val afterSlash = if (isClosing) inner.substring(1).trimStart() else inner
            val name = afterSlash.takeWhile { it.isLetterOrDigit() || it == '-' || it == ':' }.lowercase()
            val selfClosing = !isClosing && (inner.endsWith("/") || name in VOID_TAGS)
            return HtmlTag(raw, name, isClosing, selfClosing)
        }

        fun skipUntilClosing(tagName: String) {
            val closePattern = Regex("""</\s*$tagName\s*>""", RegexOption.IGNORE_CASE)
            val m = closePattern.find(text, pos)
            pos = if (m != null) m.range.last + 1 else text.length
        }

        fun readInnerHtml(tagName: String): String {
            val start = pos
            var depth = 1
            while (pos < text.length) {
                val lt = text.indexOf('<', pos)
                if (lt < 0) {
                    pos = text.length
                    return text.substring(start)
                }
                pos = lt
                if (startsWith("<!--")) {
                    val endC = text.indexOf("-->", pos + 4)
                    pos = if (endC >= 0) endC + 3 else text.length
                    continue
                }
                val tagStart = pos
                val tag = readTag() ?: break
                if (tag.name == tagName) {
                    if (tag.isClosing) {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, tagStart)
                        }
                    } else if (!tag.selfClosing) {
                        depth++
                    }
                }
            }
            return text.substring(start)
        }
    }
}
