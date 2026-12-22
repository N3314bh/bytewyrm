package app.libraryproxyreader.reader

enum class BlockTextAlign {
    START,
    CENTER,
    END,
    JUSTIFY
}

/** The publisher's layout for a list entry without a marker; sizes are multiples of body text. */
data class EntryLayout(
    val marginLeft: Float,
    val textIndent: Float,
    val fontScale: Float,
    val spaceAbove: Float,
    val spaceBelow: Float,
    val isSans: Boolean,
    val isBold: Boolean,
    /** "#rrggbb", or blank for none. */
    val background: String,
    val textColor: String
) {
    companion object {
        /** Reads the extraction script's "data-oreilly-box" value; null if malformed. */
        fun parse(value: String): EntryLayout? {
            val parts = value.split(',')
            if (parts.size != 9) return null
            val numbers = parts.take(5).map { it.toFloatOrNull() ?: return null }
            return EntryLayout(
                marginLeft = numbers[0].coerceIn(0f, 10f),
                textIndent = numbers[1].coerceIn(-10f, 10f),
                fontScale = numbers[2].coerceIn(0.6f, 2f),
                spaceAbove = numbers[3].coerceIn(0f, 4f),
                spaceBelow = numbers[4].coerceIn(0f, 4f),
                isSans = parts[5] == "1",
                isBold = parts[6] == "1",
                background = parts[7],
                textColor = parts[8]
            )
        }
    }
}

sealed class ReaderBlock {
    abstract val chapterUrl: String
    abstract val anchorIds: Set<String>

    data class ChapterMarker(
        override val chapterUrl: String,
        val title: String,
        override val anchorIds: Set<String> = emptySet()
    ) : ReaderBlock()

    data class Heading(
        override val chapterUrl: String,
        val level: Int,
        val html: String,
        override val anchorIds: Set<String> = emptySet(),
        val textAlign: BlockTextAlign? = null
    ) : ReaderBlock()

    data class Paragraph(
        override val chapterUrl: String,
        val html: String,
        override val anchorIds: Set<String> = emptySet(),
        val textAlign: BlockTextAlign? = null,
        val isFootnote: Boolean = false
    ) : ReaderBlock()

    data class ListItem(
        override val chapterUrl: String,
        val bullet: String,
        val indentLevel: Int,
        val html: String,
        override val anchorIds: Set<String> = emptySet(),
        val textAlign: BlockTextAlign? = null,
        val layout: EntryLayout? = null,
        /** The publisher shows no marker: no marker column, unlike a continuation row. */
        val hidesMarker: Boolean = false
    ) : ReaderBlock()

    data class Quote(
        override val chapterUrl: String,
        val html: String,
        override val anchorIds: Set<String> = emptySet(),
        val textAlign: BlockTextAlign? = null
    ) : ReaderBlock()

    data class CodeBlock(
        override val chapterUrl: String,
        val code: String,
        val language: String = "",
        override val anchorIds: Set<String> = emptySet()
    ) : ReaderBlock()

    data class Callout(
        override val chapterUrl: String,
        val label: String,
        val html: String,
        override val anchorIds: Set<String> = emptySet(),
        val textAlign: BlockTextAlign? = null
    ) : ReaderBlock()

    data class ImageBlock(
        override val chapterUrl: String,
        val imageUrl: String,
        val alt: String,
        val captionHtml: String = "",
        override val anchorIds: Set<String> = emptySet()
    ) : ReaderBlock()

    /**
     * Complex HTML element (table, SVG, or MathML equation) rendered on demand
     * inside a lightweight disposable WebView modal when tapped.
     */
    data class WebBlock(
        override val chapterUrl: String,
        val kind: WebBlockKind,
        val previewLabel: String,
        val rawHtml: String,
        override val anchorIds: Set<String> = emptySet()
    ) : ReaderBlock()

    data class Divider(
        override val chapterUrl: String,
        override val anchorIds: Set<String> = emptySet()
    ) : ReaderBlock()
}

enum class WebBlockKind(val displayName: String) {
    TABLE("Table"),
    SVG("Diagram"),
    MATH("Equation")
}

data class ReaderPalette(
    val background: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val link: Int,
    val codeBackground: Int,
    val codeText: Int,
    val cardBackground: Int,
    val accent: Int,
    val divider: Int
)
