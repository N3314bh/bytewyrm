package app.libraryproxyreader.ui

import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.AppNavigator
import app.libraryproxyreader.R
import app.libraryproxyreader.UiMode
import app.libraryproxyreader.auth.AuthController
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.reader.BookPreview
import app.libraryproxyreader.reader.EnginePayloads
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.reader.SearchHelper
import app.libraryproxyreader.reader.SearchRequest
import app.libraryproxyreader.reader.SearchResultItem
import app.libraryproxyreader.reader.SearchSort
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderScriptInjector

/**
 * Native search screen: query box, sort, paging, and quick topics. Searches run
 * through the hidden engine (which holds the library session) against the O'Reilly search API.
 */
class SearchController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: ReaderPreferences,
    private val engine: HiddenEngine,
    private val auth: AuthController,
    private val navigator: AppNavigator,
    private val onSearchFailed: () -> Unit = {}
) {
    private var query = ""
    private var sort = SearchSort.RELEVANCE
    private var page = 0
    private var hasMore = false
    private lateinit var adapter: SearchResultAdapter

    /**
     * A search waiting for the engine to land on a signed-in O'Reilly page; the engine
     * event router runs or abandons it once that page loads.
     */
    var pendingRequest: SearchRequest? = null

    /** The search whose reply is awaited; replies to any other are out of date. */
    private var activeSearch: SearchRequest? = null

    private val searchTimeout = Runnable {
        val request = activeSearch ?: return@Runnable
        stopLoading()
        // A search queued behind a sign-in still runs once it succeeds.
        if (auth.isLoginInProgress) return@Runnable
        pendingRequest = null
        showFailure(request)
    }

    fun setup() {
        adapter = SearchResultAdapter(onClick = ::onResultClicked)
        binding.recyclerSearchResults.layoutManager = LinearLayoutManager(activity)
        binding.recyclerSearchResults.adapter = adapter

        binding.editSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                binding.editSearchQuery.hideKeyboard()
                performSearch(binding.editSearchQuery.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }

        binding.btnSearchClear.setOnClickListener {
            binding.editSearchQuery.setText("")
            query = ""
            page = 0
            hasMore = false
            cancel()
            adapter.replaceAll(emptyList())
            showBrowsePrompt()
            binding.btnSearchClear.visibility = View.GONE
            activity.showKeyboardFor(binding.editSearchQuery)
        }

        binding.btnSearchSort.setOnClickListener { showSortDialog() }

        binding.btnSearchLoadMore.setOnClickListener {
            if (query.isBlank() || !hasMore) return@setOnClickListener
            execute(SearchRequest(query = query, sort = sort, page = page + 1))
        }

        setupQuickTopics()
    }

    /** Shows the search screen, restoring the previous query/results if any. */
    fun openScreen() {
        if (!auth.requireAuthenticated()) return
        navigator.setUiMode(UiMode.SEARCH)
        updateSortLabel()
        binding.btnSearchClear.visibility = if (query.isNotBlank()) View.VISIBLE else View.GONE
        if (query.isBlank() && adapter.itemCount == 0) {
            showBrowsePrompt()
            activity.showKeyboardFor(binding.editSearchQuery)
        } else {
            binding.editSearchQuery.setText(query)
            binding.editSearchQuery.setSelection(query.length)
            // A search given up on leaving left nothing to show, so run it again.
            val abandoned = adapter.itemCount == 0 && activeSearch == null &&
                binding.emptySearchResults.visibility != View.VISIBLE
            if (abandoned) rerunFromFirstPage()
        }
    }

    /** Runs a new search for [rawQuery]; a pasted URL is opened directly instead. */
    fun performSearch(rawQuery: String) {
        if (!auth.requireAuthenticated()) return
        val trimmed = rawQuery.trim()
        if (trimmed.isBlank()) return
        if (UrlUtils.isHttpUrl(trimmed)) {
            // Only book links: any other site could show video or audio inside the app.
            if (UrlUtils.isOreillyHost(UrlUtils.hostOf(trimmed)) && ReaderSessionController.isBookEntryUrl(trimmed)) {
                navigator.openUrl(trimmed)
            } else {
                Toast.makeText(activity, R.string.books_only, Toast.LENGTH_SHORT).show()
            }
            return
        }

        query = trimmed
        page = 0
        hasMore = false
        binding.editSearchQuery.setText(trimmed)
        binding.editSearchQuery.setSelection(trimmed.length)
        binding.btnSearchClear.visibility = View.VISIBLE
        updateSortLabel()
        execute(SearchRequest(query = trimmed, sort = sort, page = 0))
    }

    /** Runs [request] now that the engine is on a signed-in O'Reilly page. */
    fun runOnEngine(request: SearchRequest) {
        navigator.setUiMode(UiMode.SEARCH)
        // A sign-in may have outlasted the first spinner and its timeout.
        if (request.page == 0) binding.emptySearchResults.visibility = View.GONE
        startLoading(request)
        engine.evaluate(ReaderScriptInjector.buildFetchSearchScript(request))
    }

    fun onResults(rawJson: String) {
        runCatching {
            val result = EnginePayloads.parseSearchResults(rawJson, sort)
            val request = activeSearch ?: return
            if (result.query != request.query || result.sort != request.sort || result.page != request.page) return
            stopLoading()
            if (!result.ok && request.page > 0) {
                // Keep the results and paging as they were, so the page can be asked for again.
                showFailure(request)
                onSearchFailed()
                return
            }
            if (result.query == query) {
                page = result.page
                hasMore = result.hasMore
            }
            if (result.append) {
                adapter.appendAll(result.items)
            } else {
                adapter.replaceAll(result.items)
                if (result.items.isNotEmpty()) {
                    binding.recyclerSearchResults.scrollToPosition(0)
                }
            }
            val loadedCount = adapter.itemCount
            binding.txtSearchHeader.text = SearchHelper.buildHeaderText(
                query = result.query,
                loadedCount = loadedCount,
                totalCount = maxOf(result.total, loadedCount),
                sort = result.sort
            )
            binding.scrollQuickTopics.visibility = if (loadedCount == 0 && result.ok) View.VISIBLE else View.GONE
            binding.btnSearchLoadMore.visibility = if (result.ok && result.hasMore) View.VISIBLE else View.GONE
            binding.emptySearchResults.visibility = if (loadedCount == 0) View.VISIBLE else View.GONE
            binding.emptySearchResults.text = when {
                !result.ok -> SEARCH_FAILED
                loadedCount == 0 -> "No books found for \"${result.query}\"."
                else -> ""
            }
            if (!result.ok) onSearchFailed()
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle search results", it) }
    }

    private fun execute(request: SearchRequest) {
        if (!auth.requireAuthenticated()) return
        pendingRequest = null
        navigator.setUiMode(UiMode.SEARCH)
        if (request.page == 0) {
            binding.txtSearchHeader.text = "Books for \"${request.query}\""
            adapter.replaceAll(emptyList())
            binding.scrollQuickTopics.visibility = View.GONE
            binding.btnSearchLoadMore.visibility = View.GONE
            binding.emptySearchResults.visibility = View.GONE
        }
        startLoading(request)

        val savedOrigin = prefs.lastOreillyOrigin
        when {
            UrlUtils.isOreillyHost(UrlUtils.hostOf(engine.pageUrl)) -> {
                engine.evaluate(ReaderScriptInjector.buildFetchSearchScript(request))
            }
            savedOrigin.isNotBlank() -> {
                pendingRequest = request
                engine.loadUrl("$savedOrigin/home/")
            }
            prefs.hasConfiguredPortal -> {
                pendingRequest = request
                navigator.openUrl(prefs.libraryPortalUrl)
            }
            else -> {
                stopLoading()
                binding.emptySearchResults.visibility = View.VISIBLE
                binding.emptySearchResults.text = "Configure your library portal in Settings first."
            }
        }
    }

    private fun startLoading(request: SearchRequest) {
        stopLoading()
        activeSearch = request
        if (request.page == 0) {
            binding.searchSpinner.visibility = View.VISIBLE
        } else {
            binding.btnSearchLoadMore.visibility = View.GONE
            binding.loadMoreSpinner.visibility = View.VISIBLE
        }
        binding.root.postDelayed(searchTimeout, SEARCH_TIMEOUT_MS)
    }

    private fun stopLoading() {
        activeSearch = null
        binding.root.removeCallbacks(searchTimeout)
        if (binding.loadMoreSpinner.visibility == View.VISIBLE) {
            binding.btnSearchLoadMore.visibility = View.VISIBLE
        }
        binding.searchSpinner.visibility = View.GONE
        binding.loadMoreSpinner.visibility = View.GONE
    }

    /** Gives up on the current search, so that it can't bring this screen back later. */
    fun cancel() {
        pendingRequest = null
        stopLoading()
    }

    /** A sign-in is taking over the engine: run the current search again once it succeeds. */
    fun requeue() {
        val request = activeSearch ?: return
        pendingRequest = request
        stopLoading()
    }

    /** The search landed on a sign-in page instead of O'Reilly. */
    fun onSignInRequired() {
        cancel()
        if (adapter.itemCount == 0) {
            binding.emptySearchResults.visibility = View.VISIBLE
            binding.emptySearchResults.text = "Sign in, then search again."
        }
    }

    private fun showFailure(request: SearchRequest) {
        if (request.page == 0) {
            binding.emptySearchResults.visibility = View.VISIBLE
            binding.emptySearchResults.text = SEARCH_FAILED
        } else if (binding.searchResultsContainer.visibility == View.VISIBLE) {
            Toast.makeText(activity, SEARCH_FAILED, Toast.LENGTH_SHORT).show()
        }
    }

    private fun rerunFromFirstPage() {
        if (query.isNotBlank()) {
            execute(SearchRequest(query = query, sort = sort, page = 0))
        }
    }

    private fun onResultClicked(item: SearchResultItem) {
        navigator.openBook(
            item.url,
            BookPreview(
                title = item.title,
                authors = item.authors,
                publisher = item.publisher,
                description = item.description,
                coverUrl = item.coverUrl
            )
        )
    }

    private fun showSortDialog() {
        val sortOptions = SearchSort.entries
        val labels = sortOptions.map { it.label }.toTypedArray()
        val selectedIdx = sortOptions.indexOf(sort).coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity)
            .setTitle("Sort results by")
            .setSingleChoiceItems(labels, selectedIdx) { dialog, which ->
                sort = sortOptions[which]
                updateSortLabel()
                dialog.dismiss()
                rerunFromFirstPage()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateSortLabel() {
        binding.btnSearchSort.text = "${sort.label} ▾"
    }

    /** Empty state shown before any query: header, quick topics, and a hint. */
    private fun showBrowsePrompt() {
        binding.txtSearchHeader.text = "Browse book topics or enter a search"
        binding.btnSearchLoadMore.visibility = View.GONE
        binding.scrollQuickTopics.visibility = View.VISIBLE
        binding.emptySearchResults.visibility = View.VISIBLE
        binding.emptySearchResults.text = "Search O'Reilly books."
    }

    private fun setupQuickTopics() {
        binding.quickTopicsRow.removeAllViews()
        QUICK_TOPICS.forEach { topic ->
            val chip = Chip(activity).apply {
                text = topic
                isClickable = true
                setOnClickListener {
                    binding.editSearchQuery.setText(topic)
                    performSearch(topic)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = activity.dp(8f)
                }
            }
            binding.quickTopicsRow.addView(chip)
        }
    }

    companion object {
        private const val SEARCH_TIMEOUT_MS = 30_000L
        private const val SEARCH_FAILED = "Search failed. Check your connection and library sign-in, then try again."
        private val QUICK_TOPICS = listOf(
            "Python", "AI & Machine Learning", "System Design",
            "Kubernetes", "JavaScript", "Security", "Data Engineering", "Rust"
        )
    }
}
