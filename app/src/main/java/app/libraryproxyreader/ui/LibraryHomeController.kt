package app.libraryproxyreader.ui

import android.text.format.DateUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import app.libraryproxyreader.AppNavigator
import app.libraryproxyreader.AppState
import app.libraryproxyreader.auth.AuthController
import app.libraryproxyreader.data.BookTitleResolver
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.databinding.ItemProgressCardBinding
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.util.UrlUtils

/** Native library home: search box, quick actions, Continue Reading, and saved bookmarks. */
class LibraryHomeController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: ReaderPreferences,
    private val db: ReaderDatabase,
    private val state: AppState,
    private val titleResolver: BookTitleResolver,
    private val auth: AuthController,
    private val search: SearchController,
    private val navigator: AppNavigator
) {
    /** One card on the home screen. */
    private data class HomeCard(val url: String, val title: String, val scrollPercent: Int, val timestamp: Long)

    fun setup() {
        binding.cardHomeSearch.setOnClickListener {
            if (!auth.requireAuthenticated()) return@setOnClickListener
            activity.showKeyboardFor(binding.editHomeSearch)
        }
        binding.editHomeSearch.setOnClickListener {
            if (!auth.requireAuthenticated()) {
                binding.editHomeSearch.clearFocus()
            }
        }
        binding.editHomeSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            if (!auth.requireAuthenticated()) return@setOnEditorActionListener true
            val query = binding.editHomeSearch.text?.toString().orEmpty()
            if (query.isNotBlank()) {
                binding.editHomeSearch.hideKeyboard()
                search.performSearch(query)
            }
            true
        }
        binding.chipBrowseWeb.setOnClickListener {
            val currentUrl = state.currentUrl
            when {
                UrlUtils.hostOf(currentUrl).contains("oreilly.com") &&
                    !currentUrl.contains("/login", ignoreCase = true) ->
                    navigator.openUrl("https://learning.oreilly.com/home/")
                prefs.hasConfiguredPortal -> navigator.openUrl(prefs.libraryPortalUrl)
                else -> auth.showFirstRunPortalDialog()
            }
        }
        binding.chipPortalLogin.setOnClickListener { auth.reauthViaLibraryPortal() }
        binding.chipAllBookmarks.setOnClickListener {
            if (auth.requireAuthenticated()) navigator.openBookmarks()
        }
        binding.chipAllHistory.setOnClickListener {
            if (auth.requireAuthenticated()) navigator.openHistory()
        }
    }

    fun refresh() {
        // Delete non-book rows and older duplicate entries for the same book.
        db.pruneHistoryToUniqueBooks()

        val seenBooks = mutableSetOf<String>()
        val history = db.getHistory()
            .filter { ReaderSessionController.isBookEntryUrl(it.url) }
            .filter { seenBooks.add(ReaderSessionController.extractBookKey(it.url)) }
            .take(MAX_CONTINUE_READING)
            .map { HomeCard(it.url, it.title, it.scrollPercent, it.lastVisitedAt) }
        renderSection(
            history,
            binding.continueReadingList,
            binding.emptyContinueReading,
            onDelete = { card, title ->
                activity.confirmRemoveFromHistory(title) {
                    db.deleteHistoryForBook(card.url)
                    refresh()
                }
            },
            onOpen = { navigator.openBook(it.url) }
        )

        val bookmarks = db.getBookmarks()
            .filter { ReaderSessionController.isBookEntryUrl(it.url) }
            .take(MAX_BOOKMARKS)
            .map { HomeCard(it.url, it.title, it.scrollPercent, it.createdAt) }
        // A bookmark is a saved place, so it opens there rather than on the book page.
        renderSection(bookmarks, binding.homeBookmarksList, binding.emptyHomeBookmarks) {
            navigator.openUrl(it.url)
        }
    }

    private fun renderSection(
        cards: List<HomeCard>,
        container: LinearLayout,
        emptyView: TextView,
        onDelete: ((HomeCard, String) -> Unit)? = null,
        onOpen: (HomeCard) -> Unit
    ) {
        backfillTruncatedTitles(cards)
        container.removeAllViews()
        emptyView.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
        cards.forEach { entry ->
            val card = ItemProgressCardBinding.inflate(activity.layoutInflater, container, false)
            val pct = db.getOverallBookProgress(entry.url, entry.scrollPercent)
            // Only history cards can be deleted; bookmarks keep their own naming rules.
            val title = if (onDelete != null) {
                ReaderSessionController.historyDisplayTitle(entry.title, entry.url)
            } else {
                ReaderSessionController.extractBookTitle(entry.title, entry.url)
            }
            card.txtCardTitle.text = title
            if (onDelete != null) card.bindDelete(title) { onDelete(entry, title) }
            card.txtCardSubtitle.text = DateUtils.getRelativeTimeSpanString(entry.timestamp)
            card.progressCard.progress = pct
            card.txtProgressPercent.text = "$pct%"
            BookCoverLoader.load(card.imgBookCover, entry.url)
            card.root.setOnClickListener { onOpen(entry) }
            container.addView(card.root)
        }
    }

    private fun backfillTruncatedTitles(cards: List<HomeCard>) {
        if (!auth.isAuthenticated) return
        titleResolver.backfill(
            entries = cards.map { it.url to it.title },
            activeOrigin = prefs.lastOreillyOrigin,
            onTitlesUpdated = { navigator.refreshLibraryHomeIfShowing() }
        )
    }

    companion object {
        private const val MAX_CONTINUE_READING = 6
        private const val MAX_BOOKMARKS = 5
    }
}
