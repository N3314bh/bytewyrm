package app.libraryproxyreader.ui

import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.AppNavigator
import app.libraryproxyreader.R
import app.libraryproxyreader.UiMode
import app.libraryproxyreader.auth.AuthController
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.reader.EnginePayloads
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.reader.SearchFormat
import app.libraryproxyreader.reader.SearchHelper
import app.libraryproxyreader.reader.SearchRequest
import app.libraryproxyreader.reader.SearchSort
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderScriptInjector

/**
 * Native search screen: query box, format chips, sort, paging, and quick topics. Searches run
 * through the hidden engine (which holds the library session) against the O'Reilly search API.
 */
class SearchController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: ReaderPreferences,
    private val db: ReaderDatabase,
    private val engine: HiddenEngine,
    private val auth: AuthController,
    private val navigator: AppNavigator
) {
    private var query = ""
    private var format = SearchFormat.ALL
    private var sort = SearchSort.RELEVANCE
    private var page = 0
    private var hasMore = false
    private lateinit var adapter: SearchResultAdapter

    /**
     * A search waiting for the engine to land on a signed-in O'Reilly page; the engine
     * event router runs or abandons it once that page loads.
     */
    var pendingRequest: SearchRequest? = null

    fun setup() {
        adapter = SearchResultAdapter { item -> onResultClicked(item.url, item.title) }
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
            adapter.replaceAll(emptyList())
            showBrowsePrompt()
            binding.btnSearchClear.visibility = View.GONE
            activity.showKeyboardFor(binding.editSearchQuery)
        }

        binding.chipGroupSearchFormat.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val nextFormat = when (checkedId) {
                binding.chipFormatBook.id -> SearchFormat.BOOK
                binding.chipFormatVideo.id -> SearchFormat.VIDEO
                binding.chipFormatCourse.id -> SearchFormat.COURSE
                binding.chipFormatAudio.id -> SearchFormat.AUDIOBOOK
                binding.chipFormatPlaylist.id -> SearchFormat.PLAYLIST
                else -> SearchFormat.ALL
            }
            if (nextFormat != format) {
                format = nextFormat
                rerunFromFirstPage()
            }
        }

        binding.btnSearchSort.setOnClickListener { showSortDialog() }

        binding.btnSearchLoadMore.setOnClickListener {
            if (query.isBlank() || !hasMore) return@setOnClickListener
            binding.btnSearchLoadMore.isEnabled = false
            binding.btnSearchLoadMore.text = "Loading…"
            execute(SearchRequest(query = query, format = format, sort = sort, page = page + 1))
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
        }
    }

    /** Runs a new search for [rawQuery]; a pasted URL is opened directly instead. */
    fun performSearch(rawQuery: String) {
        if (!auth.requireAuthenticated()) return
        val trimmed = rawQuery.trim()
        if (trimmed.isBlank()) return
        if (UrlUtils.isHttpUrl(trimmed)) {
            navigator.openUrl(trimmed)
            return
        }

        query = trimmed
        page = 0
        hasMore = false
        binding.editSearchQuery.setText(trimmed)
        binding.editSearchQuery.setSelection(trimmed.length)
        binding.btnSearchClear.visibility = View.VISIBLE
        updateSortLabel()
        execute(SearchRequest(query = trimmed, format = format, sort = sort, page = 0))
    }

    /** Runs [request] now that the engine is on a signed-in O'Reilly page. */
    fun runOnEngine(request: SearchRequest) {
        navigator.setUiMode(UiMode.SEARCH)
        engine.evaluate(ReaderScriptInjector.buildFetchSearchScript(request))
    }

    fun onResults(rawJson: String) {
        runCatching {
            val result = EnginePayloads.parseSearchResults(rawJson, format, sort)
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
                format = result.format,
                sort = result.sort
            )
            binding.scrollQuickTopics.visibility = if (loadedCount == 0 && result.ok) View.VISIBLE else View.GONE
            binding.btnSearchLoadMore.visibility = if (result.ok && result.hasMore) View.VISIBLE else View.GONE
            binding.btnSearchLoadMore.isEnabled = true
            binding.btnSearchLoadMore.text = "Load more results"
            binding.emptySearchResults.visibility = if (loadedCount == 0) View.VISIBLE else View.GONE
            binding.emptySearchResults.text = when {
                !result.ok -> "Sign in via Library Login first, then search again."
                loadedCount == 0 -> "No results found for \"${result.query}\"."
                else -> ""
            }
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle search results", it) }
    }

    private fun execute(request: SearchRequest) {
        if (!auth.requireAuthenticated()) return
        navigator.setUiMode(UiMode.SEARCH)
        if (request.page == 0) {
            binding.txtSearchHeader.text = "Searching \"${request.query}\"…"
            adapter.replaceAll(emptyList())
            binding.scrollQuickTopics.visibility = View.GONE
            binding.btnSearchLoadMore.visibility = View.GONE
            binding.emptySearchResults.visibility = View.VISIBLE
            binding.emptySearchResults.text = "Searching O'Reilly catalog…"
        }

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
                binding.emptySearchResults.text = "Configure your library portal in Settings first."
            }
        }
    }

    private fun rerunFromFirstPage() {
        if (query.isNotBlank()) {
            execute(SearchRequest(query = query, format = format, sort = sort, page = 0))
        }
    }

    private fun onResultClicked(url: String, title: String) {
        if (title.isNotBlank() && ReaderSessionController.isBookEntryUrl(url)) {
            val targetUrl = if (prefs.lastOreillyOrigin.isNotBlank()) {
                ReaderSessionController.rewriteToActiveOrigin(url, prefs.lastOreillyOrigin)
            } else {
                url
            }
            db.recordHistory(targetUrl, title, db.getRestorePercent(targetUrl), catalogTitle = title)
        }
        navigator.openUrl(url)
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
        binding.txtSearchHeader.text = "Browse topics or enter a search"
        binding.btnSearchLoadMore.visibility = View.GONE
        binding.scrollQuickTopics.visibility = View.VISIBLE
        binding.emptySearchResults.visibility = View.VISIBLE
        binding.emptySearchResults.text = "Search O'Reilly books, videos, courses, and topics."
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
        private val QUICK_TOPICS = listOf(
            "Python", "AI & Machine Learning", "System Design",
            "Kubernetes", "JavaScript", "Security", "Data Engineering", "Rust"
        )
    }
}
