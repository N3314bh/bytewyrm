package app.libraryproxyreader.reader

enum class BlockTextAlign {
    START,
    CENTER,
    END,
    JUSTIFY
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
        val textAlign: BlockTextAlign? = null
    ) : ReaderBlock()

    data class ListItem(
        override val chapterUrl: String,
        val bullet: String,
        val indentLevel: Int,
        val html: String,
        override val anchorIds: Set<String> = emptySet(),
        val textAlign: BlockTextAlign? = null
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
