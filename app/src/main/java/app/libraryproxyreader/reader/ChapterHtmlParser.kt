package app.libraryproxyreader.reader

/**
 * Lightweight, pure-Kotlin HTML-to-ReaderBlock parser for O'Reilly chapters.
 * Produces native blocks for prose, headings, lists, quotes, callouts, code blocks,
 * and images, while isolating complex <table>, <svg>, and <math> elements into
 * on-demand WebBlock cards. LaTeX becomes text where possible (see [TexMath]), else a card too.
 */
object ChapterHtmlParser {

    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr"
    )
    private val SKIP_TAGS = setOf("script", "style", "noscript", "template")
    private val CALLOUT_CLASSES = listOf("note", "tip", "warning", "caution", "important", "sidebar", "admonition")
    private const val HIDDEN_MARKER_ATTR = "data-oreilly-marker=\"none\""
    private val ENTRY_LAYOUT_REGEX = Regex("""data-oreilly-box="([^"]*)"""")
    private val ID_ATTR_REGEX = Regex("""(?<![\w-])id\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val ANCHOR_NAME_ATTR_REGEX = Regex("""<a\b[^>]*?(?<![\w-])name\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val NAME_ATTR_REGEX = Regex("""(?<![\w-])name\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val CLASS_ATTR_REGEX = Regex("""\bclass\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val ROLE_ATTR_REGEX = Regex("""\brole\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val EPUB_TYPE_ATTR_REGEX = Regex("""\bepub:type\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val DATA_TYPE_ATTR_REGEX = Regex("""\bdata-type\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    private val FOOTNOTE_CLASS_TOKENS = setOf("footnote", "footnote-text", "footnotes", "endnote", "endnotes")
    private val FOOTNOTE_TYPE_TOKENS = setOf("footnote", "footnotes", "endnote", "endnotes", "rearnote")
    private val FOOTNOTE_ROLE_TOKENS = setOf("doc-footnote", "doc-endnote", "doc-endnotes")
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
    private val START_ATTR_REGEX = Regex("""(?<![\w-])start\s*=\s*["']?(-?\d+)""", RegexOption.IGNORE_CASE)
    private val VALUE_ATTR_REGEX = Regex("""(?<![\w-])value\s*=\s*["']?(-?\d+)""", RegexOption.IGNORE_CASE)
    private val MONOSPACE_TAG_REGEX = Regex("""<(/?)(?:code|kbd|samp)(?=[\s/>])[^>]*?(/?)>""", RegexOption.IGNORE_CASE)
    private val BR_IN_PRE_REGEX = Regex("""<br\b[^>]*>(?:\r?\n)?""", RegexOption.IGNORE_CASE)
    private val IMG_TAG_REGEX = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val FIGURE_CAPTION_REGEX = Regex("""<(figcaption|h6)\b[^>]*>([\s\S]*?)</\1\s*>""", RegexOption.IGNORE_CASE)
    private val LIST_TAG_REGEX = Regex("""<(?:ul|ol)\b""", RegexOption.IGNORE_CASE)
    private val NESTED_FIGURE_REGEX = Regex("""<figure\b""", RegexOption.IGNORE_CASE)
    private val LEADING_HEADING_REGEX = Regex("""^\s*<h([1-6])\b[^>]*>([\s\S]*?)</h\1\s*>""", RegexOption.IGNORE_CASE)
    private val ENTITY_REGEX = Regex("""&(#[xX][0-9a-fA-F]+|#\d+|[a-zA-Z]+);""")
    private val NAMED_ENTITIES = mapOf(
        "nbsp" to " ", "shy" to "\u00AD", "amp" to "&", "lt" to "<", "gt" to ">",
        "quot" to "\"", "apos" to "'", "mdash" to "—", "ndash" to "–", "hellip" to "…",
        "rsquo" to "’", "lsquo" to "‘", "rdquo" to "”", "ldquo" to "“"
    )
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
        val clean = TexMath.prepareHtml(rawHtml.trim())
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
            .replace(Regex("""^(?:chapter|section|appendix|part)\s+[0-9ivx]+(?:\.[0-9]+)*(?:\s*[:.\-–—]\s*|\s+)"""), "")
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
        inheritedAlign: BlockTextAlign? = null,
        inheritedFootnote: Boolean = false
    ) {
        val inlineBuf = StringBuilder()

        fun flushInlineParagraph() {
            val content = normalizeInlineHtml(inlineBuf.toString())
            inlineBuf.clear()
            if (hasVisibleText(content)) {
                val anchors = pendingAnchors.toSet()
                pendingAnchors.clear()
                out.add(ReaderBlock.Paragraph(chapterUrl, content, anchors, inheritedAlign, inheritedFootnote))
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
            if (name == "a") {
                val anchorName = extractAttr(tag.raw, NAME_ATTR_REGEX)
                if (anchorName.isNotBlank()) pendingAnchors.add(anchorName)
            }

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
                    val full = when {
                        // LaTeX source for the dialog to typeset, not MathML.
                        tag.raw.contains(TexMath.MARKER_ATTR) -> "<div>$inner</div>"
                        tag.selfClosing -> tag.raw
                        else -> tag.raw + inner + "</math>"
                    }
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
                        out.add(imageBlock(chapterUrl, resolved, alt, anchors))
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
                    val withBreaks = BR_IN_PRE_REGEX.replace(inner, "\n")
                    val codeText = decodeHtmlEntities(TAG_REGEX.replace(withBreaks, "")).trimEnd('\n')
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
                    val align = extractTextAlign(tag.raw, inheritedAlign)
                    if (containsComplexElement(inner)) {
                        val parsed = parseFragment(chapterUrl, inner, pendingAnchors.toSet(), listDepth, align)
                        if (parsed.isEmpty()) {
                            pendingAnchors.addAll(extractAllIds(inner))
                        } else {
                            pendingAnchors.clear()
                        }
                        out.addAll(
                            parsed.map { block ->
                                if (block is ReaderBlock.Paragraph) {
                                    ReaderBlock.Quote(chapterUrl, block.html, block.anchorIds, block.textAlign)
                                } else {
                                    block
                                }
                            }
                        )
                    } else {
                        val content = normalizeBlockTextHtml(inner)
                        if (hasVisibleText(content)) {
                            val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                            pendingAnchors.clear()
                            out.add(ReaderBlock.Quote(chapterUrl, content, anchors, align))
                        }
                    }
                }

                name == "p" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    val beforeCount = out.size
                    val isFootnote = inheritedFootnote || isFootnoteTag(tag.raw)
                    handleParagraphContent(
                        chapterUrl,
                        inner,
                        anchors,
                        out,
                        extractTextAlign(tag.raw, inheritedAlign),
                        isFootnote = isFootnote
                    )
                    if (out.size > beforeCount) {
                        pendingAnchors.clear()
                    } else {
                        pendingAnchors.addAll(anchors)
                    }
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
                            listCounter = intArrayOf(orderedListStart(tag.raw) - 1),
                            stopTag = name,
                            inheritedAlign = extractTextAlign(tag.raw, inheritedAlign),
                            inheritedFootnote = inheritedFootnote || isFootnoteTag(tag.raw)
                        )
                    }
                }

                name == "li" -> {
                    flushInlineParagraph()
                    val inner = if (tag.selfClosing) "" else cursor.readInnerHtml(name)
                    val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                    pendingAnchors.clear()
                    val explicitValue = VALUE_ATTR_REGEX.find(tag.raw)?.groupValues?.get(1)?.toIntOrNull()
                    listCounter[0] = explicitValue ?: (listCounter[0] + 1)
                    val hidesMarker = tag.raw.contains(HIDDEN_MARKER_ATTR)
                    val bullet = when {
                        hidesMarker -> ""
                        listOrdered -> "${listCounter[0]}."
                        else -> "•"
                    }
                    val indent = (listDepth - 1).coerceAtLeast(0)
                    val layout = EntryLayout.parse(extractAttr(tag.raw, ENTRY_LAYOUT_REGEX))
                    handleListItem(chapterUrl, bullet, indent, inner, anchors, out, extractTextAlign(tag.raw, inheritedAlign), layout, hidesMarker)
                }

                name in listOf("div", "section", "article", "aside", "main", "header", "footer", "nav", "figcaption", "dl", "dt", "dd") -> {
                    val cls = extractAttr(tag.raw, CLASS_ATTR_REGEX).lowercase()
                    val containerAlign = extractTextAlign(tag.raw, inheritedAlign)
                    val containerFootnote = inheritedFootnote || isFootnoteTag(tag.raw)
                    val matchedCallout = if (name == "aside" || name == "div") {
                        val dataType = extractAttr(tag.raw, DATA_TYPE_ATTR_REGEX).lowercase()
                        CALLOUT_CLASSES.firstOrNull { c ->
                            dataType == c || cls.split(WHITESPACE_REGEX).any { it == c || it.startsWith("$c-") }
                        }
                    } else null

                    if (matchedCallout != null && !tag.selfClosing) {
                        flushInlineParagraph()
                        val inner = cursor.readInnerHtml(name)
                        if (containsComplexElement(inner)) {
                            val nested = HtmlCursor(inner)
                            parseContainer(
                                nested, chapterUrl, out, pendingAnchors, listDepth, listOrdered, listCounter,
                                inheritedAlign = containerAlign,
                                inheritedFootnote = containerFootnote
                            )
                        } else {
                            val label = matchedCallout.replaceFirstChar { it.uppercase() }
                            val text = stripRepeatedTitle(inner, label)
                            val content = if (LIST_TAG_REGEX.containsMatchIn(text)) {
                                flattenWithLists(chapterUrl, text, listDepth)
                            } else {
                                normalizeBlockTextHtml(text)
                            }
                            if (hasVisibleText(content)) {
                                val anchors = pendingAnchors.toSet() + extractAllIds(inner)
                                pendingAnchors.clear()
                                out.add(ReaderBlock.Callout(chapterUrl, label, content, anchors, containerAlign))
                            }
                        }
                    } else if (!tag.selfClosing) {
                        flushInlineParagraph()
                        parseContainer(
                            cursor, chapterUrl, out, pendingAnchors, listDepth, listOrdered, listCounter,
                            stopTag = name,
                            inheritedAlign = containerAlign,
                            inheritedFootnote = containerFootnote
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
        // Captions are <figcaption>, or <h6> in O'Reilly's HTMLBook markup.
        val nested = nestedFigureRanges(inner)
        val captionMatch = FIGURE_CAPTION_REGEX.findAll(inner)
            .firstOrNull { match -> nested.none { match.range.first in it } }
        val captionHtml = captionMatch?.let { normalizeInlineHtml(it.groupValues[2]) }.orEmpty()
        val body = if (captionMatch != null) inner.removeRange(captionMatch.range) else inner
        val blocks = parseFragment(chapterUrl, body, anchors, 0, inheritedAlign).toMutableList()

        if (hasVisibleText(captionHtml)) {
            // With sub-figures the outer caption describes the group, not one image.
            val imageIndex = if (nested.isEmpty()) blocks.indexOfLast { it is ReaderBlock.ImageBlock } else -1
            if (imageIndex >= 0) {
                val image = blocks[imageIndex] as ReaderBlock.ImageBlock
                blocks[imageIndex] = image.copy(captionHtml = captionHtml)
            } else {
                val textBefore = TAG_REGEX.replace(inner.substring(0, captionMatch!!.range.first), "")
                val captionFirst = textBefore.isBlank() &&
                    !containsComplexElement(inner.substring(0, captionMatch.range.first))
                val caption = ReaderBlock.Paragraph(
                    chapterUrl,
                    captionHtml,
                    if (blocks.isEmpty()) anchors else emptySet(),
                    inheritedAlign
                )
                if (captionFirst && blocks.isNotEmpty()) {
                    // Keep the figure's anchors on whatever now renders first.
                    val first = blocks[0]
                    blocks[0] = caption.copy(anchorIds = first.anchorIds)
                    blocks.add(1, first)
                } else {
                    blocks.add(caption)
                }
            }
        }
        out.addAll(blocks)
    }

    /** Parses a nested HTML fragment into its own block list; [anchors] land on the first block. */
    private fun parseFragment(
        chapterUrl: String,
        html: String,
        anchors: Set<String>,
        listDepth: Int,
        inheritedAlign: BlockTextAlign?
    ): List<ReaderBlock> {
        val blocks = mutableListOf<ReaderBlock>()
        val pending = anchors.toMutableSet()
        parseContainer(
            HtmlCursor(html), chapterUrl, blocks, pending, listDepth, false, intArrayOf(0),
            inheritedAlign = inheritedAlign
        )
        // Trailing anchors (an empty <span id> at the end) stay reachable on the last block.
        if (pending.isNotEmpty() && blocks.isNotEmpty()) {
            blocks[blocks.lastIndex] = withExtraAnchors(blocks.last(), pending)
        }
        return blocks
    }

    private fun withExtraAnchors(block: ReaderBlock, extra: Set<String>): ReaderBlock {
        val ids = block.anchorIds + extra
        return when (block) {
            is ReaderBlock.ChapterMarker -> block.copy(anchorIds = ids)
            is ReaderBlock.Heading -> block.copy(anchorIds = ids)
            is ReaderBlock.Paragraph -> block.copy(anchorIds = ids)
            is ReaderBlock.ListItem -> block.copy(anchorIds = ids)
            is ReaderBlock.Quote -> block.copy(anchorIds = ids)
            is ReaderBlock.CodeBlock -> block.copy(anchorIds = ids)
            is ReaderBlock.Callout -> block.copy(anchorIds = ids)
            is ReaderBlock.ImageBlock -> block.copy(anchorIds = ids)
            is ReaderBlock.WebBlock -> block.copy(anchorIds = ids)
            is ReaderBlock.Divider -> block.copy(anchorIds = ids)
        }
    }

    private fun nestedFigureRanges(html: String): List<IntRange> =
        NESTED_FIGURE_REGEX.findAll(html).map { match ->
            val cursor = HtmlCursor(html)
            cursor.pos = match.range.first
            cursor.readTag()
            cursor.readInnerHtml("figure")
            match.range.first until cursor.pos
        }.toList()

    /** Drops a leading "Note"/"Tip" heading that only repeats the callout's label. */
    private fun stripRepeatedTitle(inner: String, label: String): String {
        val heading = LEADING_HEADING_REGEX.find(inner) ?: return inner
        val title = decodeHtmlEntities(TAG_REGEX.replace(heading.groupValues[2], "")).trim()
        return if (title.equals(label, ignoreCase = true)) inner.removeRange(heading.range) else inner
    }

    /** Callout text with its lists written out, so numbering survives inside one card. */
    private fun flattenWithLists(chapterUrl: String, html: String, listDepth: Int): String {
        val rows = parseFragment(chapterUrl, html, emptySet(), listDepth, null)
        val result = StringBuilder()
        rows.forEachIndexed { index, block ->
            val row = when (block) {
                is ReaderBlock.ListItem ->
                    "\u00A0\u00A0\u00A0".repeat(block.indentLevel) + "${block.bullet} ${block.html}"
                is ReaderBlock.Paragraph -> block.html
                is ReaderBlock.Heading -> "<b>${block.html}</b>"
                is ReaderBlock.Quote -> block.html
                is ReaderBlock.Callout -> block.html
                else -> return@forEachIndexed
            }
            if (result.isNotEmpty()) {
                val tightList = block is ReaderBlock.ListItem && rows[index - 1] is ReaderBlock.ListItem
                result.append(if (tightList) "<br>" else "<br><br>")
            }
            result.append(row)
        }
        return result.toString()
    }

    /** BitmapFactory can't decode SVG files, so they open in the on-demand WebView instead. */
    private fun imageBlock(chapterUrl: String, url: String, alt: String, anchors: Set<String>): ReaderBlock {
        val path = url.substringBefore('#').substringBefore('?')
        if (!path.endsWith(".svg", ignoreCase = true)) {
            return ReaderBlock.ImageBlock(chapterUrl, url, alt, "", anchors)
        }
        val html = "<img src=\"${escapeAttr(url)}\" alt=\"${escapeAttr(alt)}\"/>"
        val label = alt.ifBlank { "Tap to view vector diagram" }
        return ReaderBlock.WebBlock(chapterUrl, WebBlockKind.SVG, label, html, anchors)
    }

    private fun escapeAttr(value: String): String = value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun orderedListStart(tagRaw: String): Int =
        START_ATTR_REGEX.find(tagRaw)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun handleParagraphContent(
        chapterUrl: String,
        inner: String,
        anchors: Set<String>,
        out: MutableList<ReaderBlock>,
        textAlign: BlockTextAlign? = null,
        isFootnote: Boolean = false
    ) {
        if (inner.contains("<img", true) || inner.contains("<svg", true) ||
            inner.contains("<math", true) || inner.contains("<table", true)
        ) {
            val nested = HtmlCursor(inner)
            val tempAnchors = anchors.toMutableSet()
            parseContainer(
                nested, chapterUrl, out, tempAnchors, 0, false, intArrayOf(0),
                inheritedAlign = textAlign,
                inheritedFootnote = isFootnote
            )
            return
        }
        val content = normalizeInlineHtml(inner)
        if (hasVisibleText(content)) {
            out.add(ReaderBlock.Paragraph(chapterUrl, content, anchors, textAlign, isFootnote))
        }
    }

    private fun handleListItem(
        chapterUrl: String,
        bullet: String,
        indent: Int,
        inner: String,
        anchors: Set<String>,
        out: MutableList<ReaderBlock>,
        textAlign: BlockTextAlign? = null,
        layout: EntryLayout? = null,
        hidesMarker: Boolean = false
    ) {
        if (containsComplexElement(inner)) {
            out.addAll(complexListItem(chapterUrl, bullet, indent, inner, anchors, textAlign, hidesMarker, layout))
            return
        }

        // Split off nested <ul>/<ol> if present so child items become indented ListItems.
        val nestedListIdx = Regex("""<(ul|ol)\b""", RegexOption.IGNORE_CASE).find(inner)?.range?.first
        val headHtml = if (nestedListIdx != null) inner.substring(0, nestedListIdx) else inner
        val tailHtml = if (nestedListIdx != null) inner.substring(nestedListIdx) else ""

        val cleaned = normalizeBlockTextHtml(headHtml)
        if (hasVisibleText(cleaned)) {
            out.add(ReaderBlock.ListItem(chapterUrl, bullet, indent, cleaned, anchors, textAlign, layout, hidesMarker))
        }
        if (tailHtml.isNotBlank()) {
            val nested = HtmlCursor(tailHtml)
            val tempAnchors = mutableSetOf<String>()
            parseContainer(nested, chapterUrl, out, tempAnchors, indent + 1, false, intArrayOf(0), inheritedAlign = textAlign)
        }
    }

    /**
     * A list item with block content: text becomes list rows (only the first has the bullet),
     * while code, tables and images keep their own block types.
     */
    private fun complexListItem(
        chapterUrl: String,
        bullet: String,
        indent: Int,
        inner: String,
        anchors: Set<String>,
        textAlign: BlockTextAlign?,
        hidesMarker: Boolean,
        layout: EntryLayout?
    ): List<ReaderBlock> {
        val parsed = parseFragment(chapterUrl, inner, anchors, indent + 1, textAlign)
        val first = parsed.firstOrNull() ?: return parsed
        val startsWithText = first is ReaderBlock.Paragraph || first is ReaderBlock.ListItem
        var marker = if (startsWithText) bullet else ""
        val blocks = parsed.map { block ->
            if (block is ReaderBlock.Paragraph) {
                val row = ReaderBlock.ListItem(
                    chapterUrl, marker, indent, block.html, block.anchorIds, block.textAlign,
                    layout = layout, hidesMarker = hidesMarker
                )
                marker = ""
                row
            } else {
                block
            }
        }.toMutableList()
        // The item starts with code/an image: give the bullet its own row above it.
        if (!startsWithText && bullet.isNotEmpty()) {
            blocks.add(0, ReaderBlock.ListItem(chapterUrl, bullet, indent, "", first.anchorIds, textAlign))
        }
        return blocks
    }

    private fun containsComplexElement(html: String): Boolean {
        val lower = html.lowercase()
        return lower.contains("<table") || lower.contains("<svg") ||
            lower.contains("<math") || lower.contains("<pre") || lower.contains("<img")
    }

    private fun normalizeInlineHtml(raw: String): String {
        val monospaced = MONOSPACE_TAG_REGEX.replace(raw) { m ->
            if (m.groupValues[2] == "/") "" else "<${m.groupValues[1]}tt>"
        }
        val stripped = monospaced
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
            .let(TexMath::replaceInPlainText)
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

    private fun isFootnoteTag(tagRaw: String): Boolean {
        val role = extractAttr(tagRaw, ROLE_ATTR_REGEX).lowercase().trim()
        if (role in FOOTNOTE_ROLE_TOKENS) return true
        val epubType = extractAttr(tagRaw, EPUB_TYPE_ATTR_REGEX).lowercase()
        if (epubType.split(WHITESPACE_REGEX).any { it in FOOTNOTE_TYPE_TOKENS }) return true
        val dataType = extractAttr(tagRaw, DATA_TYPE_ATTR_REGEX).lowercase()
        if (dataType.split(WHITESPACE_REGEX).any { it in FOOTNOTE_TYPE_TOKENS }) return true
        val cls = extractAttr(tagRaw, CLASS_ATTR_REGEX).lowercase()
        return cls.split(WHITESPACE_REGEX).any { it in FOOTNOTE_CLASS_TOKENS }
    }

    private fun extractAllIds(html: String): Set<String> {
        val ids = ID_ATTR_REGEX.findAll(html)
            .mapNotNull { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } }
            .filter { it.isNotBlank() }
        val anchorNames = ANCHOR_NAME_ATTR_REGEX.findAll(html)
            .mapNotNull { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } }
            .filter { it.isNotBlank() }
        return (ids + anchorNames).toSet()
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
        return ENTITY_REGEX.replace(input) { m ->
            val body = m.groupValues[1]
            if (!body.startsWith("#")) {
                NAMED_ENTITIES[body] ?: m.value
            } else {
                val isHex = body.length > 1 && (body[1] == 'x' || body[1] == 'X')
                val code = if (isHex) body.substring(2).toIntOrNull(16) else body.substring(1).toIntOrNull()
                if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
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
