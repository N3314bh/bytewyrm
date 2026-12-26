package app.libraryproxyreader.ui

import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.text.HtmlCompat
import app.libraryproxyreader.AppNavigator
import app.libraryproxyreader.HistoryEntry
import app.libraryproxyreader.R
import app.libraryproxyreader.data.BookDetailsRepository
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.ViewBookDetailsBinding
import app.libraryproxyreader.reader.BookDetails
import app.libraryproxyreader.reader.BookInfo
import app.libraryproxyreader.reader.BookPreview
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.reader.SearchHelper
import app.libraryproxyreader.reader.TocEntry
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The book page between choosing a book and reading it: catalog details, a Start or Resume
 * button, progress and the table of contents.
 */
class BookDetailsController(
    private val activity: AppCompatActivity,
    private val binding: ViewBookDetailsBinding,
    private val prefs: ReaderPreferences,
    private val db: ReaderDatabase,
    private val repository: BookDetailsRepository,
    private val navigator: AppNavigator,
    private val userAgent: () -> String,
    private val requireSignIn: () -> Boolean,
    private val isSignedIn: () -> Boolean,
    private val onLoadFailed: () -> Unit
) {
    /** Overview URL of the book shown, or blank before the first. */
    var bookUrl = ""
        private set

    private var preview = BookPreview()
    private var info: BookInfo? = null
    private var contents: List<TocEntry> = emptyList()
    private var isLoading = false
    private var contentsFailed = false
    /** What the contents list was last built from. */
    private var listed: Pair<List<TocEntry>, TocEntry?>? = null
    /** Replies for a book the user has since left are ignored. */
    private var generation = 0

    fun setup() {
        binding.btnDetailsRead.setOnClickListener { read(resumePoint()?.url ?: bookUrl) }
        binding.btnDetailsRetry.setOnClickListener { if (requireSignIn()) reload() }
    }

    fun show(overviewUrl: String, preview: BookPreview) {
        bookUrl = overviewUrl
        this.preview = preview
        info = null
        contents = emptyList()
        contentsFailed = false
        binding.root.scrollTo(0, 0)
        load()
    }

    /** Re-reads progress, which reading or deleting history changes. */
    fun refresh() {
        if (bookUrl.isNotBlank()) render()
    }

    fun reload() {
        if (bookUrl.isNotBlank() && !isLoading) load()
    }

    fun retryIfFailed() {
        if (info == null || contentsFailed) reload()
    }

    private fun load() {
        val request = ++generation
        val stored = storedContents()
        if (stored.isNotEmpty()) contents = stored
        isLoading = true
        render()
        repository.load(bookUrl, needContents = contents.isEmpty(), userAgent = userAgent()) { result ->
            if (request != generation || activity.isFinishing || activity.isDestroyed) return@load
            isLoading = false
            info = result.info ?: info
            if (contents.isEmpty()) contents = result.contents.orEmpty()
            contentsFailed = result.contents == null && contents.isEmpty()
            result.info?.title?.takeIf { it.isNotBlank() }?.let(::saveTitle)
            render()
            if (result.info == null || contentsFailed) onLoadFailed()
        }
    }

    /** The table of contents the reader saved for this book, moved onto the current origin. */
    private fun storedContents(): List<TocEntry> {
        val json = db.getBookToc(bookKey())
            ?: resumePoint()?.let { db.getBookToc(ReaderSessionController.extractBookKey(it.url)) }
            ?: return emptyList()
        val origin = prefs.lastOreillyOrigin
        return BookDetails.parseStoredContents(json)
            .map { it.copy(url = ReaderSessionController.rewriteToActiveOrigin(it.url, origin)) }
    }

    private fun bookKey() = ReaderSessionController.extractBookKey(bookUrl)

    private fun resumePoint(): HistoryEntry? = BookDetails.resumePoint(db.getHistory(), bookUrl)

    private fun saveTitle(title: String) {
        db.updateHistoryTitleByKey(bookKey(), title)
        db.updateSlugBookmarkTitles(bookKey(), ReaderSessionController.extractBookTitle("", bookUrl), title)
    }

    /** Opens [url] in the reader, giving a book new to History its catalog title. */
    private fun read(url: String) {
        val title = info?.title.orEmpty().ifBlank { preview.title }
        // Recording the overview over a chapter entry would lose the reading position.
        // Signed out, nothing opens yet: the router remembers the target and asks to sign in.
        if (isSignedIn() && title.isNotBlank() && resumePoint() == null) {
            db.recordHistory(bookUrl, title, db.getRestorePercent(bookUrl), catalogTitle = title)
        }
        navigator.readUrl(url)
    }

    private fun render() {
        val resume = resumePoint()
        val title = info?.title.orEmpty()
            .ifBlank { preview.title }
            .ifBlank { resume?.let { ReaderSessionController.historyDisplayTitle(it.title, it.url) }.orEmpty() }
            .ifBlank { ReaderSessionController.extractBookTitle("", bookUrl) }
        binding.txtDetailsTitle.text = title
        binding.txtDetailsAuthors.showText(info?.authors.orEmpty().ifBlank { preview.authors })
        BookCoverLoader.load(binding.imgDetailsCover, bookUrl, info?.coverUrl.orEmpty().ifBlank { preview.coverUrl })

        binding.btnDetailsRead.setText(if (resume != null) R.string.book_resume else R.string.book_start)
        renderProgress(resume)
        binding.txtDetailsFacts.showText(facts())

        binding.spinnerDetails.visibility = visibleIf(isLoading)
        binding.detailsError.visibility = visibleIf(!isLoading && (info == null || contentsFailed))

        // The preview's description is already plain text; parsing it again would drop "<...>".
        val description = plainText(info?.description.orEmpty()).ifBlank { preview.description }
        binding.labelDetailsAbout.visibility = visibleIf(description.isNotBlank())
        binding.txtDetailsDescription.showText(description)

        renderContents(resume)
    }

    private fun renderProgress(resume: HistoryEntry?) {
        binding.progressDetails.visibility = visibleIf(resume != null)
        binding.txtDetailsProgress.visibility = visibleIf(resume != null)
        if (resume == null) return
        // Without the reader's table of contents only the chapter's own position is known.
        val knowsWholeBook = db.getBookToc(ReaderSessionController.extractBookKey(resume.url)) != null
        val percent = db.getOverallBookProgress(resume.url, resume.scrollPercent)
        binding.progressDetails.progress = percent
        val progress = activity.getString(
            if (knowsWholeBook) R.string.book_progress else R.string.book_chapter_progress, percent
        )
        val chapter = contents.getOrNull(ReaderSessionController.findCurrentTocIndex(resume.url, contents))
        binding.txtDetailsProgress.text = listOfNotNull(progress, chapter?.title).joinToString(" • ")
    }

    private fun facts(): String {
        val book = info
        val publisher = book?.publisher.orEmpty().ifBlank { preview.publisher }
        return listOfNotNull(
            book?.pages?.takeIf { it > 0 }?.let { activity.getString(R.string.book_pages, it) },
            SearchHelper.formatDurationOrPages(book?.durationSeconds ?: 0L, 0)
                .takeIf { it.isNotBlank() }?.let { activity.getString(R.string.book_duration, it) },
            publisher.takeIf { it.isNotBlank() }?.let { activity.getString(R.string.book_publisher, it) },
            book?.released?.takeIf { it.isNotBlank() }
                ?.let { activity.getString(R.string.book_released, formatDate(it)) },
            book?.language?.takeIf { it.isNotBlank() }?.let {
                activity.getString(R.string.book_language, Locale.forLanguageTag(it).displayLanguage.ifBlank { it })
            },
            ReaderSessionController.extractBookIsbn(bookUrl)
                .takeIf { it.isNotBlank() }?.let { activity.getString(R.string.book_isbn, it) }
        ).joinToString("\n")
    }

    private fun renderContents(resume: HistoryEntry?) {
        val current = resume?.let {
            contents.getOrNull(ReaderSessionController.findCurrentTocIndex(it.url, contents))
        }
        // Deeper subsections are left to the reader's own contents sheet.
        val shown = contents.filter { it.depth <= MAX_SHOWN_DEPTH }
        binding.labelDetailsContents.visibility = visibleIf(shown.isNotEmpty())
        // Rebuilding a long list on every resume would stutter and lose accessibility focus.
        if (listed == shown to current) return
        listed = shown to current
        val list = binding.listDetailsContents
        list.removeAllViews()
        val ripple = TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        shown.forEach { entry ->
            val row = TextView(activity).apply {
                text = entry.title
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setBackgroundResource(ripple.resourceId)
                setPadding(activity.dp(16f * entry.depth), activity.dp(12f), 0, activity.dp(12f))
                minHeight = activity.dp(48f)
                if (entry == current) {
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(activity.getColor(R.color.oreilly_red))
                    isSelected = true
                }
                setOnClickListener { read(entry.url) }
            }
            list.addView(row)
        }
    }

    private fun formatDate(isoDate: String): String = runCatching {
        LocalDate.parse(isoDate).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    }.getOrDefault(isoDate)

    private fun plainText(html: String): String = HtmlCompat
        .fromHtml(html.replace(IMAGE_TAG, ""), HtmlCompat.FROM_HTML_MODE_COMPACT)
        .toString()
        .trim()

    private fun TextView.showText(value: String) {
        text = value
        visibility = visibleIf(value.isNotBlank())
    }

    private fun visibleIf(visible: Boolean): Int = if (visible) View.VISIBLE else View.GONE

    private companion object {
        const val MAX_SHOWN_DEPTH = 1
        val IMAGE_TAG = Regex("<img[^>]*>", RegexOption.IGNORE_CASE)
    }
}
