package app.libraryproxyreader.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.util.LruCache
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.text.HtmlCompat
import androidx.recyclerview.widget.RecyclerView
import app.libraryproxyreader.ReaderFont
import app.libraryproxyreader.ReaderTextAlign
import app.libraryproxyreader.ReaderTheme
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.reader.BlockTextAlign
import app.libraryproxyreader.reader.EntryLayout
import app.libraryproxyreader.reader.ChapterHtmlParser
import app.libraryproxyreader.reader.ReaderBlock
import app.libraryproxyreader.reader.ReaderPalette
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.util.Perf

class NativeReaderAdapter(
    private val prefs: ReaderPreferences,
    private val isNightUiProvider: () -> Boolean,
    private val onLinkClick: (chapterUrl: String, href: String) -> Unit,
    private val onWebBlockClick: (ReaderBlock.WebBlock, ReaderPalette) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<ReaderBlock>()

    /** Changes whenever blocks are added or replaced, so cached positions can tell. */
    var contentVersion = 0
        private set

    private data class TextKey(
        val chapterUrl: String,
        val html: String,
        val link: Int,
        val codeBackground: Int,
        val underlineLinks: Boolean
    )

    /** Converted HTML, so scrolling back doesn't convert it again. Sized by source characters. */
    private val renderedText = object : LruCache<TextKey, CharSequence>(MAX_RENDERED_CHARS) {
        override fun sizeOf(key: TextKey, value: CharSequence): Int = key.html.length
    }

    fun setBlocks(newBlocks: List<ReaderBlock>) {
        contentVersion++
        items.clear()
        items.addAll(newBlocks)
        notifyDataSetChanged()
    }

    fun appendBlocks(newBlocks: List<ReaderBlock>) {
        if (newBlocks.isEmpty()) return
        val start = items.size
        contentVersion++
        items.addAll(newBlocks)
        notifyItemRangeInserted(start, newBlocks.size)
        if (start > 0) notifyItemChanged(start - 1, PAYLOAD_SPACING)
    }

    fun prependBlocks(newBlocks: List<ReaderBlock>) {
        if (newBlocks.isEmpty()) return
        val hadItems = items.isNotEmpty()
        contentVersion++
        items.addAll(0, newBlocks)
        notifyItemRangeInserted(0, newBlocks.size)
        if (hadItems) notifyItemChanged(newBlocks.size, PAYLOAD_SPACING)
    }

    fun currentBlocks(): List<ReaderBlock> = items

    fun hasChapter(chapterUrl: String): Boolean {
        val target = ReaderSessionController.canonicalChapterKey(chapterUrl)
        return items.any { ReaderSessionController.canonicalChapterKey(it.chapterUrl) == target }
    }

    fun firstChapterUrl(): String? = items.firstOrNull()?.chapterUrl

    fun lastChapterUrl(): String? = items.lastOrNull()?.chapterUrl

    fun findAnchorPosition(
        chapterUrl: String,
        anchorId: String,
        restrictToChapter: Boolean = false
    ): Int {
        if (anchorId.isBlank()) return -1
        val targetChapter = ReaderSessionController.canonicalChapterKey(chapterUrl)
        val sameChapterExact = items.indexOfFirst {
            ReaderSessionController.canonicalChapterKey(it.chapterUrl) == targetChapter && anchorId in it.anchorIds
        }
        if (sameChapterExact >= 0) return sameChapterExact
        val sameChapterIgnoreCase = items.indexOfFirst { block ->
            ReaderSessionController.canonicalChapterKey(block.chapterUrl) == targetChapter &&
                block.anchorIds.any { it.equals(anchorId, ignoreCase = true) }
        }
        if (sameChapterIgnoreCase >= 0 || restrictToChapter) return sameChapterIgnoreCase
        val anyExact = items.indexOfFirst { anchorId in it.anchorIds }
        if (anyExact >= 0) return anyExact
        return items.indexOfFirst { block ->
            block.anchorIds.any { it.equals(anchorId, ignoreCase = true) }
        }
    }

    /** [ReaderSessionController.findBlockPositions] over the blocks of [chapterUrl]. */
    fun findAnchorPositions(chapterUrl: String, anchorIds: List<String>): List<Int> {
        val target = ReaderSessionController.canonicalChapterKey(chapterUrl)
        val blockAnchors = items.map { block ->
            block.anchorIds.takeIf { ReaderSessionController.canonicalChapterKey(block.chapterUrl) == target }
        }
        return ReaderSessionController.findBlockPositions(blockAnchors, anchorIds)
    }

    fun findChapterStartPosition(chapterUrl: String): Int {
        val targetChapter = ReaderSessionController.canonicalChapterKey(chapterUrl)
        return items.indexOfFirst {
            ReaderSessionController.canonicalChapterKey(it.chapterUrl) == targetChapter
        }
    }

    fun findChapterEndPosition(chapterUrl: String): Int {
        val targetChapter = ReaderSessionController.canonicalChapterKey(chapterUrl)
        return items.indexOfLast {
            ReaderSessionController.canonicalChapterKey(it.chapterUrl) == targetChapter
        }
    }

    fun computeChapterProgress(chapterUrl: String, firstVisible: Int, lastVisible: Int): Int {
        val target = ReaderSessionController.canonicalChapterKey(chapterUrl)
        val start = items.indexOfFirst { ReaderSessionController.canonicalChapterKey(it.chapterUrl) == target }
        val end = items.indexOfLast { ReaderSessionController.canonicalChapterKey(it.chapterUrl) == target }
        if (start < 0 || end < start) return 0
        if (start == end) return 100
        val current = lastVisible.coerceIn(start, end)
        val frac = (current - start).toDouble() / (end - start).toDouble()
        return (frac * 100.0).toInt().coerceIn(0, 100)
    }

    fun refreshStyle() {
        notifyDataSetChanged()
    }

    fun currentPalette(): ReaderPalette {
        val effective = when (prefs.readerTheme) {
            ReaderTheme.SITE -> if (isNightUiProvider()) ReaderTheme.DARK else ReaderTheme.LIGHT
            else -> prefs.readerTheme
        }
        return when (effective) {
            ReaderTheme.DARK -> ReaderPalette(
                background = Color.parseColor("#121212"),
                textPrimary = Color.parseColor("#E6E6E6"),
                textSecondary = Color.parseColor("#A3A3A3"),
                link = Color.parseColor("#FF7A8F"),
                codeBackground = Color.parseColor("#1E1E22"),
                codeText = Color.parseColor("#E2E8F0"),
                cardBackground = Color.parseColor("#1C1C1E"),
                accent = Color.parseColor("#D3002D"),
                divider = Color.parseColor("#2E2E32")
            )
            ReaderTheme.SEPIA -> ReaderPalette(
                background = Color.parseColor("#F4ECD8"),
                textPrimary = Color.parseColor("#3B3123"),
                textSecondary = Color.parseColor("#6E5D46"),
                link = Color.parseColor("#A50023"),
                codeBackground = Color.parseColor("#EAE0C8"),
                codeText = Color.parseColor("#2E261B"),
                cardBackground = Color.parseColor("#ECE2CA"),
                accent = Color.parseColor("#A50023"),
                divider = Color.parseColor("#D6C9AD")
            )
            else -> ReaderPalette(
                background = Color.parseColor("#FFFFFF"),
                textPrimary = Color.parseColor("#1A1A1A"),
                textSecondary = Color.parseColor("#5F6368"),
                link = Color.parseColor("#B50026"),
                codeBackground = Color.parseColor("#F3F4F6"),
                codeText = Color.parseColor("#1F2937"),
                cardBackground = Color.parseColor("#F7F7F9"),
                accent = Color.parseColor("#D3002D"),
                divider = Color.parseColor("#E0E0E0")
            )
        }
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is ReaderBlock.ChapterMarker -> TYPE_CHAPTER_MARKER
        is ReaderBlock.Heading -> TYPE_HEADING
        is ReaderBlock.Paragraph -> TYPE_PARAGRAPH
        is ReaderBlock.ListItem -> TYPE_LIST_ITEM
        is ReaderBlock.Quote -> TYPE_QUOTE
        is ReaderBlock.CodeBlock -> TYPE_CODE
        is ReaderBlock.Callout -> TYPE_CALLOUT
        is ReaderBlock.ImageBlock -> TYPE_IMAGE
        is ReaderBlock.WebBlock -> TYPE_WEB
        is ReaderBlock.Divider -> TYPE_DIVIDER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        return when (viewType) {
            TYPE_CHAPTER_MARKER -> {
                val wrap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = matchWrap()
                }
                val rule = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1)
                    ).apply { bottomMargin = dp(ctx, 12) }
                }
                val title = TextView(ctx).apply {
                    setTextIsSelectable(true)
                    setTypeface(null, Typeface.BOLD)
                }
                wrap.addView(rule)
                wrap.addView(title)
                MarkerVH(wrap, rule, title)
            }
            TYPE_CODE -> {
                val outer = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = matchWrap()
                }
                val lang = TextView(ctx).apply {
                    textSize = 10f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                }
                val hScroll = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val codeView = TextView(ctx).apply {
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setHorizontallyScrolling(true)
                }
                hScroll.addView(codeView)
                outer.addView(lang)
                outer.addView(hScroll)
                CodeVH(outer, lang, hScroll, codeView)
            }
            TYPE_LIST_ITEM -> {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = matchWrap()
                }
                val bullet = TextView(ctx).apply {
                    // Grows for numbers like "469." instead of wrapping them.
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    minWidth = dp(ctx, 24)
                    setPadding(0, 0, dp(ctx, 4), 0)
                    maxLines = 1
                }
                val body = createBodyTextView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                }
                row.addView(bullet)
                row.addView(body)
                ListVH(row, bullet, body)
            }
            TYPE_QUOTE, TYPE_CALLOUT -> {
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = matchWrap()
                }
                val label = TextView(ctx).apply {
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    visibility = View.GONE
                }
                val body = createBodyTextView(ctx)
                card.addView(label)
                card.addView(body)
                CardTextVH(card, label, body)
            }
            TYPE_IMAGE -> {
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = matchWrap()
                }
                val img = ImageView(ctx).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val cap = createBodyTextView(ctx).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    visibility = View.GONE
                }
                col.addView(img)
                col.addView(cap)
                ImageVH(col, img, cap)
            }
            TYPE_WEB -> {
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = matchWrap()
                    isClickable = true
                    isFocusable = true
                }
                val badge = TextView(ctx).apply {
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                }
                val preview = TextView(ctx).apply {
                    maxLines = 2
                    textSize = 13f
                }
                val cta = TextView(ctx).apply {
                    text = "Tap to view full interactive render ›"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                }
                card.addView(badge)
                card.addView(preview)
                card.addView(cta)
                WebVH(card, badge, preview, cta)
            }
            TYPE_DIVIDER -> {
                val wrap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = matchWrap()
                }
                val line = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1)
                    )
                }
                wrap.addView(line)
                DividerVH(wrap, line)
            }
            else -> {
                val tv = createBodyTextView(ctx).apply {
                    layoutParams = matchWrap()
                }
                TextVH(tv)
            }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SPACING }) {
            val ctx = holder.itemView.context
            val scale = prefs.fontSizePercent / 100f
            val (topPad, botPad) = computeVerticalPadding(ctx, position, scale)
            val v = holder.itemView
            v.setPadding(v.paddingLeft, topPad, v.paddingRight, botPad)
            if (holder is MarkerVH) {
                holder.rule.visibility = if (position == 0) View.GONE else View.VISIBLE
            }
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) =
        Perf.time("bind block (UI)") { bind(holder, position) }

    private fun bind(holder: RecyclerView.ViewHolder, position: Int) {
        val block = items[position]
        val ctx = holder.itemView.context
        val palette = currentPalette()
        val marginH = dp(ctx, prefs.sideMarginPx.coerceAtLeast(10))
        val scale = prefs.fontSizePercent / 100f
        val bodySp = 16f * scale
        val lineMult = prefs.lineHeightPercent / 100f
        val typeface = resolveTypeface()
        val (topPad, botPad) = computeVerticalPadding(ctx, position, scale)

        when (block) {
            is ReaderBlock.ChapterMarker -> {
                val vh = holder as MarkerVH
                vh.root.setPadding(marginH, topPad, marginH, botPad)
                vh.rule.visibility = if (position == 0) View.GONE else View.VISIBLE
                vh.rule.setBackgroundColor(palette.divider)
                vh.title.text = block.title
                vh.title.setTextColor(palette.textPrimary)
                vh.title.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * 1.6f)
                vh.title.setLineSpacing(0f, 1.2f)
                vh.title.setTypeface(typeface, Typeface.BOLD)
                vh.title.gravity = Gravity.START
                vh.title.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }

            is ReaderBlock.Heading -> {
                val tv = (holder as TextVH).textView
                val mult = when (block.level) {
                    1 -> 1.6f
                    2 -> 1.35f
                    3 -> 1.18f
                    else -> 1.08f
                }
                val headingLineMult = when (block.level) {
                    1 -> 1.2f
                    2 -> 1.22f
                    else -> 1.25f
                }
                tv.setPadding(marginH, topPad, marginH, botPad)
                tv.setTextColor(palette.textPrimary)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * mult)
                tv.setLineSpacing(0f, headingLineMult)
                tv.setTypeface(typeface, Typeface.BOLD)
                tv.text = renderHtml(block.chapterUrl, block.html, palette)
                tv.movementMethod = LinkMovementMethod.getInstance()
                applyTextLayout(tv, isProse = false, blockAlign = block.textAlign)
            }

            is ReaderBlock.Paragraph -> {
                val tv = (holder as TextVH).textView
                if (block.isFootnote) {
                    val footnoteIndent = marginH + dp(ctx, 14)
                    tv.setPadding(footnoteIndent, topPad, marginH, botPad)
                    tv.setTextColor(palette.textSecondary)
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * 0.85f)
                    tv.setLineSpacing(0f, (lineMult * 0.94f).coerceAtLeast(1.2f))
                } else {
                    tv.setPadding(marginH, topPad, marginH, botPad)
                    tv.setTextColor(palette.textPrimary)
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp)
                    tv.setLineSpacing(0f, lineMult)
                }
                tv.setTypeface(typeface, Typeface.NORMAL)
                tv.text = renderHtml(block.chapterUrl, block.html, palette)
                tv.movementMethod = LinkMovementMethod.getInstance()
                applyTextLayout(tv, isProse = true, blockAlign = block.textAlign)
            }

            is ReaderBlock.ListItem -> {
                val vh = holder as ListVH
                val extraIndent = dp(ctx, block.indentLevel * 18)
                vh.root.setPadding(marginH + extraIndent, topPad, marginH, botPad)
                vh.bullet.text = block.bullet
                vh.bullet.visibility = if (block.hidesMarker) View.GONE else View.VISIBLE
                vh.bullet.setTextColor(palette.textSecondary)
                vh.bullet.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp)
                vh.body.setTextColor(palette.textPrimary)
                vh.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp)
                vh.body.setLineSpacing(0f, lineMult)
                vh.body.setTypeface(typeface, Typeface.NORMAL)
                val layout = block.layout
                vh.body.setPadding(0, 0, 0, 0)
                vh.body.background = null
                (vh.body.layoutParams as LinearLayout.LayoutParams).leftMargin = 0
                if (layout == null) {
                    vh.body.text = renderHtml(block.chapterUrl, block.html, palette)
                } else {
                    bindEntry(ctx, vh, block, layout, palette, bodySp, typeface)
                }
                vh.body.movementMethod = LinkMovementMethod.getInstance()
                applyTextLayout(vh.body, isProse = layout == null, blockAlign = block.textAlign)
            }

            is ReaderBlock.Quote -> {
                val vh = holder as CardTextVH
                vh.card.setPadding(marginH, topPad, marginH, botPad)
                vh.card.background = null
                vh.label.visibility = View.GONE
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 8).toFloat()
                    setColor(palette.cardBackground)
                    setStroke(dp(ctx, 1), palette.divider)
                }
                vh.body.background = bg
                vh.body.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 10))
                vh.body.setTextColor(palette.textSecondary)
                vh.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * 0.96f)
                vh.body.setLineSpacing(0f, lineMult)
                vh.body.setTypeface(typeface, Typeface.ITALIC)
                vh.body.text = renderHtml(block.chapterUrl, block.html, palette)
                vh.body.movementMethod = LinkMovementMethod.getInstance()
                applyTextLayout(vh.body, isProse = true, blockAlign = block.textAlign)
            }

            is ReaderBlock.Callout -> {
                val vh = holder as CardTextVH
                vh.card.setPadding(marginH, topPad, marginH, botPad)
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 8).toFloat()
                    setColor(palette.cardBackground)
                    setStroke(dp(ctx, 1), palette.accent)
                }
                vh.card.background = null
                vh.label.visibility = View.VISIBLE
                vh.label.text = block.label.uppercase()
                vh.label.setTextColor(palette.accent)
                vh.label.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 2))
                vh.label.background = GradientDrawable().apply {
                    setColor(palette.cardBackground)
                    cornerRadii = floatArrayOf(
                        dp(ctx, 8).toFloat(), dp(ctx, 8).toFloat(),
                        dp(ctx, 8).toFloat(), dp(ctx, 8).toFloat(),
                        0f, 0f, 0f, 0f
                    )
                }
                vh.body.background = GradientDrawable().apply {
                    setColor(palette.cardBackground)
                    cornerRadii = floatArrayOf(
                        0f, 0f, 0f, 0f,
                        dp(ctx, 8).toFloat(), dp(ctx, 8).toFloat(),
                        dp(ctx, 8).toFloat(), dp(ctx, 8).toFloat()
                    )
                }
                vh.body.setPadding(dp(ctx, 14), dp(ctx, 2), dp(ctx, 14), dp(ctx, 12))
                vh.body.setTextColor(palette.textPrimary)
                vh.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * 0.94f)
                vh.body.setLineSpacing(0f, lineMult)
                vh.body.setTypeface(typeface, Typeface.NORMAL)
                vh.body.text = renderHtml(block.chapterUrl, block.html, palette)
                vh.body.movementMethod = LinkMovementMethod.getInstance()
                applyTextLayout(vh.body, isProse = true, blockAlign = block.textAlign)
                @Suppress("UNUSED_VARIABLE")
                val ignored = bg
            }

            is ReaderBlock.CodeBlock -> {
                val vh = holder as CodeVH
                vh.outer.setPadding(marginH, topPad, marginH, botPad)
                if (block.language.isNotBlank()) {
                    vh.lang.visibility = View.VISIBLE
                    vh.lang.text = block.language
                    vh.lang.setTextColor(palette.textSecondary)
                    vh.lang.setPadding(dp(ctx, 2), 0, 0, dp(ctx, 4))
                } else {
                    vh.lang.visibility = View.GONE
                }
                vh.hScroll.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 8).toFloat()
                    setColor(palette.codeBackground)
                    setStroke(dp(ctx, 1), palette.divider)
                }
                vh.code.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                vh.code.text = block.code
                vh.code.setTextColor(palette.codeText)
                vh.code.setTextSize(TypedValue.COMPLEX_UNIT_SP, (13f * scale).coerceAtLeast(11f))
                vh.code.setLineSpacing(0f, 1.35f)
            }

            is ReaderBlock.ImageBlock -> {
                val vh = holder as ImageVH
                vh.root.setPadding(marginH, topPad, marginH, botPad)
                ReaderImageLoader.load(vh.image, block.imageUrl, block.chapterUrl)
                vh.image.contentDescription = block.alt
                vh.image.setOnClickListener {
                    if (block.imageUrl.isNotBlank()) {
                        ImageViewerDialog.show(ctx, block)
                    }
                }
                if (block.captionHtml.isNotBlank()) {
                    vh.caption.visibility = View.VISIBLE
                    vh.caption.setPadding(0, scaledDp(ctx, 8, scale), 0, 0)
                    vh.caption.setTextColor(palette.textSecondary)
                    vh.caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * 0.85f)
                    vh.caption.setLineSpacing(0f, 1.35f)
                    vh.caption.text = renderHtml(block.chapterUrl, block.captionHtml, palette)
                    vh.caption.movementMethod = LinkMovementMethod.getInstance()
                    applyHyphenation(vh.caption, isProse = false)
                } else {
                    vh.caption.visibility = View.GONE
                }
            }

            is ReaderBlock.WebBlock -> {
                val vh = holder as WebVH
                vh.card.setPadding(marginH, topPad, marginH, botPad)
                val innerBg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 10).toFloat()
                    setColor(palette.cardBackground)
                    setStroke(dp(ctx, 1), palette.divider)
                }
                vh.badge.text = block.kind.displayName.uppercase()
                vh.badge.setTextColor(palette.accent)
                vh.badge.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 4))
                vh.preview.text = block.previewLabel
                vh.preview.setTextColor(palette.textPrimary)
                vh.preview.setPadding(dp(ctx, 14), 0, dp(ctx, 14), dp(ctx, 6))
                vh.cta.setTextColor(palette.link)
                vh.cta.setPadding(dp(ctx, 14), 0, dp(ctx, 14), dp(ctx, 12))
                vh.card.background = null
                vh.badge.background = GradientDrawable().apply {
                    setColor(palette.cardBackground)
                    cornerRadii = floatArrayOf(
                        dp(ctx, 10).toFloat(), dp(ctx, 10).toFloat(),
                        dp(ctx, 10).toFloat(), dp(ctx, 10).toFloat(),
                        0f, 0f, 0f, 0f
                    )
                }
                vh.preview.setBackgroundColor(palette.cardBackground)
                vh.cta.background = GradientDrawable().apply {
                    setColor(palette.cardBackground)
                    cornerRadii = floatArrayOf(
                        0f, 0f, 0f, 0f,
                        dp(ctx, 10).toFloat(), dp(ctx, 10).toFloat(),
                        dp(ctx, 10).toFloat(), dp(ctx, 10).toFloat()
                    )
                }
                vh.card.setOnClickListener { onWebBlockClick(block, palette) }
                @Suppress("UNUSED_VARIABLE")
                val ignored = innerBg
            }

            is ReaderBlock.Divider -> {
                val vh = holder as DividerVH
                vh.root.setPadding(marginH, topPad, marginH, botPad)
                vh.line.setBackgroundColor(palette.divider)
            }
        }
    }

    /** A Contents-style entry, laid out as the publisher does. An explicit font choice still wins. */
    private fun bindEntry(
        ctx: Context,
        vh: ListVH,
        block: ReaderBlock.ListItem,
        layout: EntryLayout,
        palette: ReaderPalette,
        bodySp: Float,
        typeface: Typeface
    ) {
        val bodyPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, bodySp, ctx.resources.displayMetrics)
        val face = if (layout.isSans && prefs.readerFont == ReaderFont.DEFAULT) Typeface.SANS_SERIF else typeface
        vh.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySp * layout.fontScale)
        vh.body.setTypeface(face, if (layout.isBold) Typeface.BOLD else Typeface.NORMAL)

        val text = SpannableString(renderHtml(block.chapterUrl, block.html, palette, underlineLinks = false))
        // CSS: text-indent moves the first line relative to the margin (negative = hanging).
        // Capped so large fonts on a narrow screen still leave room for the words.
        val maxMargin = ctx.resources.displayMetrics.widthPixels * 2 / 5
        val margin = (layout.marginLeft * bodyPx).toInt().coerceAtMost(maxMargin)
        val first = (margin + (layout.textIndent * bodyPx).toInt()).coerceAtLeast(0)
        val box = layout.background.takeIf { it.isNotBlank() }
            ?.let { runCatching { Color.parseColor(it) }.getOrNull() }
        // A box starts at the margin, so there the margin goes outside the view.
        val rest = if (box != null) 0 else margin
        val firstLine = if (box != null) (first - margin).coerceAtLeast(0) else first
        // text-indent applies once, not again after each line break.
        val firstEnd = text.indexOf('\n').let { if (it < 0) text.length else it + 1 }
        text.setSpan(LeadingMarginSpan.Standard(firstLine, rest), 0, firstEnd, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        if (firstEnd < text.length) {
            text.setSpan(LeadingMarginSpan.Standard(rest), firstEnd, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        }

        if (box != null) {
            (vh.body.layoutParams as LinearLayout.LayoutParams).leftMargin = margin
            vh.body.setBackgroundColor(box)
            vh.body.setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2))
            runCatching { Color.parseColor(layout.textColor) }.getOrNull()?.let { color ->
                vh.body.setTextColor(color)
                // Links take the box's text colour so they stay readable on it.
                text.getSpans(0, text.length, ClickableSpan::class.java).forEach {
                    text.setSpan(ForegroundColorSpan(color), text.getSpanStart(it), text.getSpanEnd(it), 0)
                }
            }
        }
        vh.body.text = text
    }

    private fun renderHtml(
        chapterUrl: String,
        html: String,
        palette: ReaderPalette,
        underlineLinks: Boolean = true
    ): CharSequence {
        val key = TextKey(chapterUrl, html, palette.link, palette.codeBackground, underlineLinks)
        return renderedText.get(key)
            ?: Perf.time("convert block text (UI)") { convertHtml(chapterUrl, html, palette, underlineLinks) }
                .also { renderedText.put(key, it) }
    }

    private fun convertHtml(
        chapterUrl: String,
        html: String,
        palette: ReaderPalette,
        underlineLinks: Boolean
    ): CharSequence {
        val spanned = HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT)
        val ssb = SpannableStringBuilder(spanned)
        // Trim leading/trailing whitespace & newlines injected by HtmlCompat so every line starts flush.
        while (ssb.isNotEmpty() && (ssb.first() == '\n' || ssb.first() == ' ' || ssb.first() == '\t' || ssb.first() == '\u00A0')) {
            ssb.delete(0, 1)
        }
        while (ssb.isNotEmpty() && ssb.last() == '\n') {
            ssb.delete(ssb.length - 1, ssb.length)
        }
        val urlSpans = ssb.getSpans(0, ssb.length, URLSpan::class.java)
        for (span in urlSpans) {
            val start = ssb.getSpanStart(span)
            val end = ssb.getSpanEnd(span)
            val flags = ssb.getSpanFlags(span)
            val rawHref = span.url.orEmpty()
            val resolved = if (rawHref.startsWith("#")) rawHref else ChapterHtmlParser.resolveUrl(chapterUrl, rawHref)
            ssb.removeSpan(span)
            ssb.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) {
                    onLinkClick(chapterUrl, resolved)
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.color = palette.link
                    ds.isUnderlineText = underlineLinks
                }
            }, start, end, flags)
        }
        val ttSpans = ssb.getSpans(0, ssb.length, TypefaceSpan::class.java)
        for (span in ttSpans) {
            if (span.family == "monospace") {
                val start = ssb.getSpanStart(span)
                val end = ssb.getSpanEnd(span)
                val flags = ssb.getSpanFlags(span)
                ssb.setSpan(
                    android.text.style.BackgroundColorSpan(palette.codeBackground),
                    start, end, flags
                )
            }
        }
        return SpannedString(ssb)
    }

    private fun applyTextLayout(tv: TextView, isProse: Boolean, blockAlign: BlockTextAlign? = null) {
        val effectiveAlign = when (prefs.readerTextAlign) {
            ReaderTextAlign.ORIGINAL -> blockAlign ?: BlockTextAlign.START
            ReaderTextAlign.LEFT -> BlockTextAlign.START
            ReaderTextAlign.CENTER -> BlockTextAlign.CENTER
            ReaderTextAlign.RIGHT -> BlockTextAlign.END
            ReaderTextAlign.JUSTIFY -> BlockTextAlign.JUSTIFY
        }
        when (effectiveAlign) {
            BlockTextAlign.CENTER -> {
                tv.gravity = Gravity.CENTER_HORIZONTAL
                tv.textAlignment = View.TEXT_ALIGNMENT_CENTER
            }
            BlockTextAlign.END -> {
                tv.gravity = Gravity.END
                tv.textAlignment = View.TEXT_ALIGNMENT_VIEW_END
            }
            BlockTextAlign.START, BlockTextAlign.JUSTIFY -> {
                tv.gravity = Gravity.START
                tv.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            tv.justificationMode = if (isProse && effectiveAlign == BlockTextAlign.JUSTIFY) {
                android.text.Layout.JUSTIFICATION_MODE_INTER_WORD
            } else {
                android.text.Layout.JUSTIFICATION_MODE_NONE
            }
        }
        applyHyphenation(tv, isProse, effectiveAlign)
    }

    private fun applyHyphenation(
        tv: TextView,
        isProse: Boolean,
        effectiveAlign: BlockTextAlign = BlockTextAlign.START
    ) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            // Centered and right-aligned text (epigraphs, attributions, captions) reads better without hyphens.
            val allowHyphenation = isProse &&
                prefs.readerHyphenation &&
                (effectiveAlign == BlockTextAlign.START || effectiveAlign == BlockTextAlign.JUSTIFY)
            if (allowHyphenation) {
                tv.hyphenationFrequency = if (effectiveAlign == BlockTextAlign.JUSTIFY) {
                    android.text.Layout.HYPHENATION_FREQUENCY_FULL
                } else {
                    android.text.Layout.HYPHENATION_FREQUENCY_NORMAL
                }
                tv.breakStrategy = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
                } else {
                    android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
                }
            } else {
                tv.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                tv.breakStrategy = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    if (isProse) {
                        android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE
                    } else {
                        android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
                    }
                } else if (isProse) {
                    android.text.Layout.BREAK_STRATEGY_SIMPLE
                } else {
                    android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
                }
            }
        }
    }

    private fun resolveTypeface(): Typeface = when (prefs.readerFont) {
        ReaderFont.SERIF -> Typeface.SERIF
        ReaderFont.SANS -> Typeface.SANS_SERIF
        ReaderFont.MONO -> Typeface.MONOSPACE
        ReaderFont.DEFAULT -> Typeface.SERIF
    }

    private fun createBodyTextView(ctx: Context): TextView = TextView(ctx).apply {
        setTextIsSelectable(true)
        linksClickable = true
    }

    private fun matchWrap(): RecyclerView.LayoutParams = RecyclerView.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun computeVerticalPadding(ctx: Context, position: Int, scale: Float): Pair<Int, Int> {
        val curr = items[position]
        val prev = items.getOrNull(position - 1)
        val next = items.getOrNull(position + 1)

        val currTop = entryMarginDp(curr, above = true) ?: desiredTopMarginDp(curr, position)
        val currBottom = entryMarginDp(curr, above = false) ?: desiredBottomMarginDp(curr, next)
        val topDp = if (prev == null) currTop else maxOf(entryMarginDp(prev, above = false) ?: desiredBottomMarginDp(prev, curr), currTop)
        val bottomDp = if (next == null) currBottom else 0
        return scaledDp(ctx, topDp, scale) to scaledDp(ctx, bottomDp, scale)
    }

    private fun entryMarginDp(block: ReaderBlock, above: Boolean): Int? {
        val layout = (block as? ReaderBlock.ListItem)?.layout ?: return null
        val ratio = if (above) layout.spaceAbove else layout.spaceBelow
        return (ratio * BASE_TEXT_DP).toInt().coerceAtLeast(MIN_ENTRY_MARGIN_DP)
    }

    private fun desiredTopMarginDp(block: ReaderBlock, position: Int): Int = when (block) {
        is ReaderBlock.ChapterMarker -> if (position == 0) 18 else 36
        is ReaderBlock.Heading -> when (block.level) {
            1 -> 28
            2 -> 24
            3 -> 20
            else -> 16
        }
        is ReaderBlock.Paragraph -> if (block.isFootnote) 6 else 14
        is ReaderBlock.ListItem -> {
            val prev = items.getOrNull(position - 1)
            if (prev is ReaderBlock.ListItem) 6 else 14
        }
        is ReaderBlock.ImageBlock -> 20
        is ReaderBlock.Quote, is ReaderBlock.Callout, is ReaderBlock.CodeBlock, is ReaderBlock.WebBlock -> 18
        is ReaderBlock.Divider -> 20
    }

    private fun desiredBottomMarginDp(block: ReaderBlock, next: ReaderBlock?): Int = when (block) {
        is ReaderBlock.ChapterMarker -> 16
        is ReaderBlock.Heading -> when (block.level) {
            1 -> 14
            2 -> 12
            3 -> 10
            else -> 8
        }
        is ReaderBlock.Paragraph -> when {
            block.isFootnote && next is ReaderBlock.Paragraph && next.isFootnote -> 6
            block.isFootnote -> 12
            else -> 14
        }
        is ReaderBlock.ListItem -> if (next is ReaderBlock.ListItem) 6 else 14
        is ReaderBlock.ImageBlock -> 20
        is ReaderBlock.Quote, is ReaderBlock.Callout, is ReaderBlock.CodeBlock, is ReaderBlock.WebBlock -> 18
        is ReaderBlock.Divider -> 20
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun scaledDp(ctx: Context, value: Int, scale: Float): Int =
        (value * scale * ctx.resources.displayMetrics.density).toInt()

    private class TextVH(val textView: TextView) : RecyclerView.ViewHolder(textView)
    private class MarkerVH(val root: LinearLayout, val rule: View, val title: TextView) : RecyclerView.ViewHolder(root)
    private class CodeVH(val outer: LinearLayout, val lang: TextView, val hScroll: HorizontalScrollView, val code: TextView) : RecyclerView.ViewHolder(outer)
    private class ListVH(val root: LinearLayout, val bullet: TextView, val body: TextView) : RecyclerView.ViewHolder(root)
    private class CardTextVH(val card: LinearLayout, val label: TextView, val body: TextView) : RecyclerView.ViewHolder(card)
    private class ImageVH(val root: LinearLayout, val image: ImageView, val caption: TextView) : RecyclerView.ViewHolder(root)
    private class WebVH(val card: LinearLayout, val badge: TextView, val preview: TextView, val cta: TextView) : RecyclerView.ViewHolder(card)
    private class DividerVH(val root: LinearLayout, val line: View) : RecyclerView.ViewHolder(root)

    companion object {
        private const val TYPE_CHAPTER_MARKER = 0
        private const val TYPE_HEADING = 1
        private const val TYPE_PARAGRAPH = 2
        private const val TYPE_LIST_ITEM = 3
        private const val TYPE_QUOTE = 4
        private const val TYPE_CODE = 5
        private const val TYPE_CALLOUT = 6
        private const val TYPE_IMAGE = 7
        private const val TYPE_WEB = 8
        private const val TYPE_DIVIDER = 9
        private const val PAYLOAD_SPACING = "spacing"
        private const val MAX_RENDERED_CHARS = 400_000
        private const val BASE_TEXT_DP = 16
        private const val MIN_ENTRY_MARGIN_DP = 3
    }
}
