package app.libraryproxyreader.ui

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.libraryproxyreader.AppNavigator
import app.libraryproxyreader.AppState
import app.libraryproxyreader.UiMode
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.reader.BookChapterMeta
import app.libraryproxyreader.reader.CachedChapter
import app.libraryproxyreader.reader.ChapterCache
import app.libraryproxyreader.reader.ChapterHtmlParser
import app.libraryproxyreader.reader.EnginePayloads
import app.libraryproxyreader.reader.HiddenLoadPurpose
import app.libraryproxyreader.reader.ReaderBlock
import app.libraryproxyreader.reader.ReaderNavState
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.reader.ReaderUiStateDeriver
import app.libraryproxyreader.reader.TocEntry
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderScriptInjector

/**
 * The native chapter reader: renders chapters the hidden engine extracts into a RecyclerView,
 * scrolls continuously across chapter boundaries, prefetches neighbours into [chapterCache],
 * and keeps the Prev/Next bar, book progress bar and TOC in sync.
 */
class ReaderController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: ReaderPreferences,
    private val db: ReaderDatabase,
    private val state: AppState,
    private val engine: HiddenEngine,
    private val chrome: ReaderChromeController,
    private val navigator: AppNavigator
) {
    val chapterCache = ChapterCache()

    private lateinit var adapter: NativeReaderAdapter
    private lateinit var layoutManager: LinearLayoutManager
    private val handler = Handler(Looper.getMainLooper())

    // Book structure
    private var chapterToc: List<TocEntry> = emptyList()
    private var bookTocBookKey = ""
    private var bookProgressChapters: List<BookChapterMeta> = emptyList()
    private var prevChapterUrl = ""
    private var nextChapterUrl = ""

    // Loading / scrolling state
    private val preloadQueue = ArrayDeque<String>()
    private var userHasScrolled = false
    private var isAppendingChapter = false
    private var isPrependingChapter = false
    private var pendingFragment: String? = null
    private var skipNextRestoreScroll = false

    var isChapterNavLoading = false
        private set
    private val chapterNavTimeoutRunnable = Runnable {
        if (isChapterNavLoading) {
            isChapterNavLoading = false
            binding.progressBar.visibility = View.GONE
            updateChapterNavVisibility(state.currentUrl)
        }
    }

    private val isReading: Boolean get() = state.uiMode == UiMode.READER

    fun setup() {
        setupRecyclerView()
        setupChapterNavBar()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
    }

    // region Setup

    private fun setupRecyclerView() {
        layoutManager = LinearLayoutManager(activity)
        adapter = NativeReaderAdapter(
            prefs = prefs,
            isNightUiProvider = { activity.isNightUi(prefs) },
            onLinkClick = { chapterUrl, href -> onLinkClicked(chapterUrl, href) },
            onWebBlockClick = { block, palette -> WebBlockDialog.show(activity, block, palette) }
        )
        val rv = binding.readerRecyclerView
        rv.layoutManager = layoutManager
        rv.adapter = adapter

        val tapDetector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                chrome.toggleReaderChrome()
                return false
            }
        })
        rv.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                tapDetector.onTouchEvent(e)
                return false
            }
        })
        rv.setBackgroundColor(adapter.currentPalette().background)
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    userHasScrolled = true
                    chrome.hideForUserScroll()
                    checkContinuousChapterBoundary(allowAppend = true, allowPrepend = true)
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE && userHasScrolled) {
                    checkContinuousChapterBoundary(allowAppend = true, allowPrepend = true)
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                onReaderScrolled(dy)
            }
        })
    }

    private fun setupChapterNavBar() {
        binding.btnPrevChapter.setOnClickListener {
            val target = deriveNavState().prevUrl
            when {
                target.isNotBlank() -> openAdjacentChapter(target)
                state.uiMode == UiMode.AUTH -> engine.evaluate(ReaderScriptInjector.buildPrevChapterScript())
                else -> Toast.makeText(activity, "You are at the first chapter", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnNextChapter.setOnClickListener {
            val target = deriveNavState().nextUrl
            when {
                target.isNotBlank() -> openAdjacentChapter(target)
                state.uiMode == UiMode.AUTH -> engine.evaluate(ReaderScriptInjector.buildNextChapterScript())
                else -> Toast.makeText(activity, "You are at the last chapter", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openAdjacentChapter(url: String) {
        skipNextRestoreScroll = true
        navigator.openUrl(url)
    }

    // endregion

    // region Mode transitions

    /** Called by MainActivity whenever it switches to a non-reader mode. */
    fun onLeaveReader() {
        handler.removeCallbacks(chapterNavTimeoutRunnable)
        isChapterNavLoading = false
        skipNextRestoreScroll = false
    }

    /** Re-derives the nav bar and book progress for the current chapter. */
    fun refreshNavState() {
        updateChapterNavVisibility(state.currentUrl)
        updateBookProgressBar(state.currentUrl, state.currentScrollPercent)
    }

    /** Re-applies theme/typography to the rendered chapter. */
    fun applyStyle() {
        binding.readerRecyclerView.setBackgroundColor(adapter.currentPalette().background)
        adapter.refreshStyle()
    }

    fun showTocSheet() {
        if (chapterToc.isEmpty()) {
            Toast.makeText(activity, "Open a book chapter to view its Table of Contents", Toast.LENGTH_SHORT).show()
            return
        }
        val nav = deriveNavState()
        TocSheet.show(
            activity = activity,
            entries = chapterToc,
            activeIndex = nav.activeTocIndex,
            subtitle = nav.tocSubtitle,
            onSelect = { entry -> navigator.openUrl(entry.url) }
        )
    }

    // endregion

    // region Opening chapters

    /**
     * Resets per-navigation state before loading anything new: scroll %, subtitle, and the
     * `#fragment` to jump to once the next chapter renders.
     */
    fun prepareForNavigation(fragment: String?) {
        state.currentScrollPercent = 0
        binding.toolbar.subtitle = null
        state.lastRestoredUrl = ""
        pendingFragment = fragment
    }

    fun clearPreloadQueue() = preloadQueue.clear()

    /**
     * Opens an O'Reilly chapter or book-overview [url] (already rewritten onto the active
     * library origin) in the native reader: instantly from cache when possible, otherwise by
     * loading it in the hidden engine while the reader shows a loading state.
     */
    fun openChapter(url: String, fragment: String?) {
        val key = normalizeCacheKey(url)
        if (isReading && fragment != null && adapter.hasChapter(key)) {
            scrollToAnchor(key, fragment)
            return
        }

        val isBookOverview = ReaderSessionController.isBookOverviewUrl(url)
        val switchingBook = state.currentUrl.isNotBlank() &&
            extractBookKey(url) != extractBookKey(state.currentUrl)
        if (switchingBook) {
            resetForNewBook()
        }
        prepareForNavigation(fragment)

        if (!isBookOverview) {
            val cached = chapterCache[key]
            if (cached != null) {
                // Instant chapter switch from the prefetch cache. Cancel any in-flight hidden
                // load so a late extraction can't overwrite this chapter or snap back.
                engine.cancel()
                displayCachedChapter(cached, fragment)
                return
            }
        }

        val upgradedPreload = !isBookOverview && engine.upgradeActivePreloadTo(HiddenLoadPurpose.DISPLAY, url)
        if (!upgradedPreload) {
            engine.begin(HiddenLoadPurpose.DISPLAY, url)
        }
        preloadQueue.clear()
        if (switchingBook) {
            showBookLoadingPlaceholder(url)
        }
        if (!isReading) {
            navigator.setUiMode(UiMode.READER)
        }
        // Keep the native reader visible while the hidden engine fetches the chapter.
        setChapterNavLoading(true)
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.progress = 15

        if (isBookOverview) {
            engine.loadUrl(url)
        } else if (!upgradedPreload) {
            engine.navigate(url, HiddenLoadPurpose.DISPLAY)
        }
    }

    private fun resetForNewBook() {
        chapterToc = emptyList()
        bookTocBookKey = ""
        bookProgressChapters = emptyList()
        prevChapterUrl = ""
        nextChapterUrl = ""
        state.currentTitle = ""
        binding.toolbar.title = ""
    }

    private fun showBookLoadingPlaceholder(url: String) {
        binding.readerRecyclerView.setBackgroundColor(adapter.currentPalette().background)
        adapter.setBlocks(listOf(ReaderBlock.Paragraph(chapterUrl = url, html = "<i>Loading book…</i>")))
    }

    private fun displayCachedChapter(chapter: CachedChapter, fragmentOverride: String? = null) {
        state.currentUrl = chapter.url
        state.currentTitle = chapter.title.ifBlank { state.currentTitle }
        // Only trust the cached prev/next when present; otherwise resolve from the book TOC.
        val (resolvedPrev, resolvedNext) = resolveAdjacent(chapter.url, chapter.prevUrl, chapter.nextUrl)
        prevChapterUrl = resolvedPrev
        nextChapterUrl = resolvedNext

        // Use the chapter URL (not just the origin) as the base so relative links like
        // ch01.html and images/fig1.png resolve inside /library/view/<book>/<isbn>/.
        val baseUrl = chapter.url.substringBefore("#")
        val targetFragment = fragmentOverride ?: pendingFragment
        pendingFragment = null
        userHasScrolled = false
        isAppendingChapter = false
        isPrependingChapter = false

        val blocks = ChapterHtmlParser.parse(
            chapterUrl = baseUrl,
            chapterTitle = state.currentTitle,
            rawHtml = chapter.html,
            includeChapterMarker = true
        )
        binding.readerRecyclerView.setBackgroundColor(adapter.currentPalette().background)
        adapter.setBlocks(blocks)
        setChapterNavLoading(false)
        binding.progressBar.visibility = View.GONE
        navigator.setUiMode(UiMode.READER)
        binding.toolbar.title = state.currentTitle
        val saved = db.getScrollProgress(chapter.url)
        state.currentScrollPercent = saved
        binding.toolbar.subtitle = progressSubtitle(saved)
        db.recordHistory(chapter.url, state.currentTitle, saved)
        prefs.lastUrl = chapter.url

        when {
            !targetFragment.isNullOrBlank() -> scrollToAnchor(baseUrl, targetFragment)
            skipNextRestoreScroll -> {
                skipNextRestoreScroll = false
                layoutManager.scrollToPositionWithOffset(0, 0)
            }
            saved > 2 && blocks.size > 1 -> {
                val targetPos = ((saved / 100.0) * (blocks.size - 1)).toInt().coerceIn(0, blocks.lastIndex)
                layoutManager.scrollToPositionWithOffset(targetPos, 0)
            }
            else -> layoutManager.scrollToPositionWithOffset(0, 0)
        }
        binding.readerRecyclerView.post {
            // If the chapter restored near 100% (or fits on one screen), append the next
            // chapter now so scrolling forward rolls over without bouncing back first.
            checkContinuousChapterBoundary(allowAppend = true, allowPrepend = false)
        }
        loadBookTocIfNeeded(chapter.url)
        updateChapterNavVisibility(chapter.url)
        updateBookProgressBar(chapter.url, saved)
        navigator.updateBookmarkIcon()
        prefetchSurroundingChapters(chapter.url, resolvedPrev, resolvedNext)
    }

    private fun loadBookTocIfNeeded(chapterUrl: String) {
        val bookKey = extractBookKey(chapterUrl)
        if (!bookKey.contains("/library/view/") || bookKey == bookTocBookKey) return
        // Hydrate the persisted TOC immediately so the book progress bar and TOC never
        // flash or fall back to single-chapter percent.
        db.getBookToc(bookKey)?.let { cachedTocJson ->
            onBookTocFetched(cachedTocJson, persist = false)
        }
        if (bookKey == bookTocBookKey) return
        // Give the passive TOC observer a head start; then fall back to a single read-only
        // GET if the page didn't request /table-of-contents/ on its own.
        engine.postDelayed(TOC_FALLBACK_DELAY_MS) {
            if (isReading && bookTocBookKey != bookKey) {
                engine.evaluate(ReaderScriptInjector.buildFetchBookTocScript(chapterUrl))
            }
        }
    }

    // endregion

    // region Links & anchors

    private fun onLinkClicked(chapterUrl: String, linkUrl: String) {
        if (linkUrl.isBlank()) return
        if (linkUrl.startsWith("#")) {
            scrollToAnchor(chapterUrl, linkUrl.removePrefix("#"))
            return
        }
        val parsed = Uri.parse(linkUrl)
        val linkHost = parsed.host?.lowercase().orEmpty()
        val frag = parsed.fragment?.takeIf { it.isNotBlank() }
        when {
            isReading && frag != null && normalizeCacheKey(linkUrl) == normalizeCacheKey(state.currentUrl) ->
                scrollToAnchor(state.currentUrl, frag)
            UrlUtils.isOreillyHost(linkHost) -> navigator.openUrl(linkUrl)
            UrlUtils.isHttpUrl(linkUrl) -> navigator.openExternalUrl(linkUrl)
        }
    }

    private fun scrollToAnchor(chapterUrl: String, anchorId: String) {
        val pos = adapter.findAnchorPosition(chapterUrl, anchorId)
        if (pos >= 0) {
            layoutManager.scrollToPositionWithOffset(pos, activity.dp(24f))
        }
    }

    // endregion

    // region Continuous scrolling

    private fun onReaderScrolled(dy: Int) {
        if (!isReading || adapter.itemCount == 0) return
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
        val lastVisible = layoutManager.findLastVisibleItemPosition()
        if (firstVisible == RecyclerView.NO_POSITION || lastVisible == RecyclerView.NO_POSITION) return

        val blocks = adapter.currentBlocks()
        val topBlock = blocks.getOrNull(firstVisible) ?: return
        val topChapterKey = normalizeCacheKey(topBlock.chapterUrl)
        val chapterPct = adapter.computeChapterProgress(topChapterKey, firstVisible, lastVisible)
        val topCanonical = ReaderSessionController.canonicalChapterKey(topChapterKey)

        if (topChapterKey.isNotBlank() &&
            topCanonical != ReaderSessionController.canonicalChapterKey(state.currentUrl)
        ) {
            // A different chapter scrolled to the top: it becomes the active chapter.
            val title = blocks.firstNotNullOfOrNull { block ->
                (block as? ReaderBlock.ChapterMarker)
                    ?.takeIf { ReaderSessionController.canonicalChapterKey(it.chapterUrl) == topCanonical }
                    ?.title
            } ?: chapterCache[topChapterKey]?.title.orEmpty()
            onActiveChapterChanged(topChapterKey, title, chapterPct)
        } else if (userHasScrolled && chapterPct != state.currentScrollPercent) {
            state.currentScrollPercent = chapterPct
            binding.toolbar.subtitle = progressSubtitle(chapterPct)
            updateBookProgressBar(state.currentUrl, chapterPct)
            db.updateScrollProgress(state.currentUrl, chapterPct)
        }

        // Direction-gated continuous inter-chapter scrolling (handles dy == 0 edge cases too).
        checkContinuousChapterBoundary(
            allowAppend = userHasScrolled && dy >= 0,
            allowPrepend = userHasScrolled && dy <= 0
        )
    }

    private fun checkContinuousChapterBoundary(allowAppend: Boolean, allowPrepend: Boolean) {
        if (!isReading) return
        val total = adapter.itemCount
        if (total == 0) return
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
        val lastVisible = layoutManager.findLastVisibleItemPosition()
        if (firstVisible == RecyclerView.NO_POSITION || lastVisible == RecyclerView.NO_POSITION) return

        // Self-heal stale flags if a hidden load was superseded, cancelled, or dropped.
        if (isAppendingChapter && engine.activePurpose != HiddenLoadPurpose.APPEND) {
            isAppendingChapter = false
        }
        if (isPrependingChapter && engine.activePurpose != HiddenLoadPurpose.PREPEND) {
            isPrependingChapter = false
        }

        val rv = binding.readerRecyclerView
        if (allowAppend && !isAppendingChapter) {
            val nearBottom = lastVisible >= total - 3 || !rv.canScrollVertically(1)
            if (nearBottom) {
                adapter.lastChapterUrl()?.takeIf { it.isNotBlank() }?.let {
                    requestAdjacentChapter(it, isNext = true)
                }
            }
        }
        if (allowPrepend && !isPrependingChapter) {
            val nearTop = firstVisible <= 1 || !rv.canScrollVertically(-1)
            if (nearTop) {
                adapter.firstChapterUrl()?.takeIf { it.isNotBlank() }?.let {
                    requestAdjacentChapter(it, isNext = false)
                }
            }
        }
    }

    /** Appends (or prepends) the chapter after (or before) [anchorUrl], from cache or via the engine. */
    private fun requestAdjacentChapter(anchorUrl: String, isNext: Boolean) {
        if (!isReading) return
        val anchorKey = normalizeCacheKey(anchorUrl)
        val anchorCached = chapterCache[anchorKey]
        val delta = if (isNext) +1 else -1
        val domAdjacent = if (isNext) nextChapterUrl else prevChapterUrl
        val rawTarget = (if (isNext) anchorCached?.nextUrl else anchorCached?.prevUrl)
            ?.takeIf { normalizeCacheKey(it) != anchorKey }.orEmpty()
            .ifBlank { findAdjacentTocUrl(anchorKey, delta) }
            .ifBlank {
                if (anchorKey == normalizeCacheKey(state.currentUrl)) {
                    domAdjacent.takeIf { normalizeCacheKey(it) != anchorKey }.orEmpty()
                } else ""
            }
        val targetKey = normalizeCacheKey(rawTarget)
        Log.d(
            HiddenEngine.TAG,
            "continuousReq isNext=$isNext anchor=$anchorKey target=$targetKey cached=${chapterCache.containsKey(targetKey)} has=${adapter.hasChapter(targetKey)} activePurpose=${engine.activePurpose} activeUrl=${engine.activeUrl}"
        )
        if (targetKey.isBlank() || targetKey == anchorKey || adapter.hasChapter(targetKey)) {
            setAdjacentLoading(isNext, false)
            return
        }

        val cached = chapterCache[targetKey]
        if (cached != null) {
            setAdjacentLoading(isNext, true)
            if (isNext) appendChapter(cached) else prependChapter(cached)
            val adjPrev = cached.prevUrl.ifBlank { findAdjacentTocUrl(targetKey, -1) }
            val adjNext = cached.nextUrl.ifBlank { findAdjacentTocUrl(targetKey, +1) }
            prefetchSurroundingChapters(targetKey, adjPrev, adjNext)
        } else {
            val purpose = if (isNext) HiddenLoadPurpose.APPEND else HiddenLoadPurpose.PREPEND
            setAdjacentLoading(isNext, true)
            // If the engine is already preloading this exact chapter, just upgrade its purpose.
            if (engine.upgradeActivePreloadTo(purpose, targetKey)) return
            engine.begin(purpose, targetKey)
            engine.navigate(targetKey, purpose)
        }
    }

    private fun setAdjacentLoading(isNext: Boolean, loading: Boolean) {
        if (isNext) isAppendingChapter = loading else isPrependingChapter = loading
    }

    private fun appendChapter(chapter: CachedChapter) {
        isAppendingChapter = false
        val key = normalizeCacheKey(chapter.url)
        if (adapter.hasChapter(key)) return
        adapter.appendBlocks(parseChapterBlocks(key, chapter))
    }

    private fun prependChapter(chapter: CachedChapter) {
        isPrependingChapter = false
        val key = normalizeCacheKey(chapter.url)
        if (adapter.hasChapter(key)) return
        // Keep the user's visual position stable while content is inserted above it.
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
        val topOffset = if (firstVisible != RecyclerView.NO_POSITION) {
            layoutManager.findViewByPosition(firstVisible)?.top ?: 0
        } else 0
        val blocks = parseChapterBlocks(key, chapter)
        adapter.prependBlocks(blocks)
        if (firstVisible != RecyclerView.NO_POSITION) {
            layoutManager.scrollToPositionWithOffset(firstVisible + blocks.size, topOffset)
        }
    }

    private fun parseChapterBlocks(key: String, chapter: CachedChapter): List<ReaderBlock> =
        ChapterHtmlParser.parse(
            chapterUrl = key,
            chapterTitle = chapter.title,
            rawHtml = chapter.html,
            includeChapterMarker = true
        )

    private fun onActiveChapterChanged(url: String, title: String, percent: Int) {
        if (!isReading || url.isBlank()) return
        val key = normalizeCacheKey(url)
        state.currentUrl = key
        if (title.isNotBlank()) state.currentTitle = title
        state.currentScrollPercent = percent

        val cached = chapterCache[key]
        val (resolvedPrev, resolvedNext) = resolveAdjacent(key, cached?.prevUrl.orEmpty(), cached?.nextUrl.orEmpty())
        prevChapterUrl = resolvedPrev
        nextChapterUrl = resolvedNext

        binding.toolbar.title = state.currentTitle
        binding.toolbar.subtitle = progressSubtitle(percent)
        prefs.lastUrl = key
        db.recordHistory(key, state.currentTitle, percent)
        updateChapterNavVisibility(key)
        updateBookProgressBar(key, percent)
        navigator.updateBookmarkIcon()
        prefetchSurroundingChapters(key, resolvedPrev, resolvedNext)
    }

    // endregion

    // region Prefetching

    private fun prefetchSurroundingChapters(currentChapterUrl: String, prevUrl: String, nextUrl: String) {
        val candidates = linkedSetOf<String>()
        if (nextUrl.isNotBlank()) candidates.add(nextUrl)
        if (prevUrl.isNotBlank()) candidates.add(prevUrl)

        // Also look ahead up to 3 more top-level chapters from the book's TOC.
        val topLevel = chapterToc.filterNot { it.isSub }.map { normalizeCacheKey(it.url) }.distinct()
        val idx = topLevel.indexOf(normalizeCacheKey(currentChapterUrl))
        if (idx >= 0) {
            for (offset in 1..PREFETCH_LOOKAHEAD) {
                topLevel.getOrNull(idx + offset)?.let(candidates::add)
            }
        }

        val currentKey = normalizeCacheKey(currentChapterUrl)
        candidates.forEach { target ->
            val key = normalizeCacheKey(target)
            if (key.isNotBlank() &&
                key != currentKey &&
                !chapterCache.containsKey(key) &&
                key != engine.activeUrl &&
                !preloadQueue.contains(key)
            ) {
                preloadQueue.addLast(key)
            }
        }
        pumpPreloadQueue()
    }

    private fun pumpPreloadQueue() {
        if (!isReading || engine.isBusy) return
        while (preloadQueue.isNotEmpty()) {
            val nextKey = preloadQueue.removeFirst()
            if (chapterCache.containsKey(nextKey)) continue
            engine.begin(HiddenLoadPurpose.PRELOAD, nextKey)
            engine.navigate(nextKey, HiddenLoadPurpose.PRELOAD)
            return
        }
    }

    // endregion

    // region Engine events

    /** The engine extracted a chapter from the page it loaded. */
    fun onChapterExtracted(rawJson: String) {
        runCatching {
            val payload = EnginePayloads.parseChapter(rawJson)
            val url = payload.url
            val key = normalizeCacheKey(url)
            val requestedKey = engine.activeUrl
            val purpose = if (isReading) engine.activePurpose else HiddenLoadPurpose.DISPLAY
            val isSilent = purpose != HiddenLoadPurpose.DISPLAY
            val title = payload.title.ifBlank { if (isSilent) "" else state.currentTitle }

            // Reject stale extractions from a previously loaded book or chapter so we never
            // display or cache the wrong chapter under the newly requested URL.
            val sameBookAsRequested = engine.session.canAliasUnderRequestedKey(url)
            if (purpose == HiddenLoadPurpose.DISPLAY && !engine.session.shouldAcceptDisplayExtraction(url)) {
                return
            }
            val isBackground = purpose == HiddenLoadPurpose.APPEND ||
                purpose == HiddenLoadPurpose.PREPEND ||
                purpose == HiddenLoadPurpose.PRELOAD
            if (isBackground && !engine.session.shouldAcceptBackgroundExtraction(url)) {
                return
            }

            if (!isSilent) {
                prevChapterUrl = payload.prevUrl
                nextChapterUrl = payload.nextUrl
            }

            val hasOfficialTocForBook = bookProgressChapters.isNotEmpty() && extractBookKey(url) == bookTocBookKey
            if (!hasOfficialTocForBook && payload.toc.isNotEmpty() && (!isSilent || chapterToc.isEmpty())) {
                chapterToc = payload.toc
            }

            if (payload.html.isBlank()) {
                engine.clearRequest()
                if (isSilent) {
                    when (purpose) {
                        HiddenLoadPurpose.APPEND -> isAppendingChapter = false
                        HiddenLoadPurpose.PREPEND -> isPrependingChapter = false
                        else -> Unit
                    }
                    pumpPreloadQueue()
                } else {
                    setChapterNavLoading(false)
                    binding.progressBar.visibility = View.GONE
                }
                return
            }

            val chapter = payload.toCachedChapter(titleOverride = title)
            chapterCache[key] = chapter
            if (!requestedKey.isNullOrBlank() && requestedKey != key && sameBookAsRequested) {
                chapterCache[requestedKey] = chapter
            }
            when (purpose) {
                HiddenLoadPurpose.APPEND -> {
                    engine.clearRequest()
                    appendChapter(chapter)
                    val nextOfNext = chapter.nextUrl.ifBlank { findAdjacentTocUrl(key, +1) }
                    prefetchSurroundingChapters(key, chapter.prevUrl, nextOfNext)
                }
                HiddenLoadPurpose.PREPEND -> {
                    engine.clearRequest()
                    prependChapter(chapter)
                    val prevOfPrev = chapter.prevUrl.ifBlank { findAdjacentTocUrl(key, -1) }
                    prefetchSurroundingChapters(key, prevOfPrev, chapter.nextUrl)
                }
                HiddenLoadPurpose.PRELOAD -> {
                    engine.clearRequest()
                    pumpPreloadQueue()
                }
                HiddenLoadPurpose.IDLE -> {
                    // Duplicate/late extraction from a background load — cache only, never yank the reader.
                }
                HiddenLoadPurpose.DISPLAY -> {
                    engine.clearRequest()
                    displayCachedChapter(chapter)
                }
            }
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle extracted chapter", it) }
    }

    /** A chapter was fetched in the background without navigating the engine. */
    fun onChapterPrefetched(rawJson: String) {
        runCatching {
            val payload = EnginePayloads.parseChapter(rawJson)
            if (payload.url.isBlank() || payload.failed || payload.html.isBlank()) return
            val chapter = payload.toCachedChapter()
            chapterCache[normalizeCacheKey(payload.url)] = chapter
            if (chapter.url == state.currentUrl) {
                updateChapterNavVisibility(state.currentUrl)
            }
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle prefetched chapter", it) }
    }

    /** The official structured TOC for a book arrived (live, or from the DB when [persist] is false). */
    fun onBookTocFetched(rawJson: String, persist: Boolean = true) {
        runCatching {
            val payload = EnginePayloads.parseBookToc(rawJson)
            val bookKey = payload.bookKey
            if (bookKey.isBlank()) return
            if (persist) {
                db.saveBookToc(bookKey, rawJson)
            }
            if (!engine.session.shouldApplyBookToc(bookKey, state.currentUrl)) return
            val chapters = payload.chapters
            if (chapters.isEmpty()) return

            bookTocBookKey = bookKey
            bookProgressChapters = chapters.filter { it.depth == 0 }.ifEmpty { chapters }
            // Prefer the official TOC (including subsections) over the sparse DOM-scraped list.
            chapterToc = chapters.map {
                TocEntry(title = it.title, url = it.url, isSub = it.depth > 0, depth = it.depth)
            }
            updateBookProgressBar(state.currentUrl, state.currentScrollPercent)
            if (isReading) {
                updateChapterNavVisibility(state.currentUrl)
                checkContinuousChapterBoundary(allowAppend = true, allowPrepend = false)
            }
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle book TOC", it) }
    }

    /** The engine resolved a book overview page to its first chapter. */
    fun onBookStartUrlResolved(startUrl: String) {
        if (engine.activePurpose != HiddenLoadPurpose.DISPLAY) return
        if (startUrl.isNotBlank() && !ReaderSessionController.isBookOverviewUrl(startUrl)) {
            val requestedKey = engine.activeUrl
            if (requestedKey.isNullOrBlank() || extractBookKey(startUrl) == extractBookKey(requestedKey)) {
                navigator.openUrl(startUrl)
            }
        } else {
            engine.clearRequest()
            binding.progressBar.visibility = View.GONE
            Toast.makeText(activity, "Couldn't find starting chapter for this book.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * A background (append/prepend/preload) load landed somewhere other than a chapter.
     * @param sessionLost the engine was redirected to a login page; pause preloading.
     */
    fun abortBackgroundLoad(sessionLost: Boolean) {
        val purpose = engine.activePurpose
        engine.clearRequest()
        when {
            purpose == HiddenLoadPurpose.APPEND -> isAppendingChapter = false
            purpose == HiddenLoadPurpose.PREPEND -> isPrependingChapter = false
            purpose == HiddenLoadPurpose.PRELOAD && sessionLost -> preloadQueue.clear()
        }
    }

    // endregion

    // region Nav bar & progress

    fun setChapterNavLoading(loading: Boolean) {
        handler.removeCallbacks(chapterNavTimeoutRunnable)
        isChapterNavLoading = loading
        if (loading) {
            if (isReading && !chrome.isFullscreen) {
                chrome.setReaderChromeVisible(true, scheduleAutoHide = false)
            }
            handler.postDelayed(chapterNavTimeoutRunnable, CHAPTER_NAV_TIMEOUT_MS)
        }
        updateChapterNavVisibility(state.currentUrl)
    }

    private fun deriveNavState(): ReaderNavState = ReaderUiStateDeriver.deriveNavState(
        currentUrl = state.currentUrl,
        chapterToc = chapterToc,
        domPrevUrl = prevChapterUrl,
        domNextUrl = nextChapterUrl,
        activeOrigin = prefs.lastOreillyOrigin,
        isLoading = isChapterNavLoading,
        chromeVisible = chrome.readerChromeVisible,
        isFullscreen = chrome.isFullscreen,
        inReaderMode = isReading
    )

    fun updateChapterNavVisibility(url: String) {
        val nav = deriveNavState()
        prevChapterUrl = nav.prevUrl
        nextChapterUrl = nav.nextUrl
        binding.chapterNavBar.visibility = if (nav.showNavBar) View.VISIBLE else View.GONE
        binding.btnPrevChapter.isEnabled = nav.canPrev
        binding.btnPrevChapter.alpha = if (nav.canPrev) 1f else 0.4f
        binding.btnNextChapter.isEnabled = nav.canNext
        binding.btnNextChapter.alpha = if (nav.canNext) 1f else 0.4f
        updateBookProgressBar(url, state.currentScrollPercent)
    }

    private fun updateBookProgressBar(chapterUrl: String, chapterPercent: Int) {
        val show = isReading && !chrome.isFullscreen
        binding.bookProgressBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val overallPct = ReaderSessionController.computeOverallBookProgress(
            chapterUrl = chapterUrl,
            chapterPercent = chapterPercent,
            bookTocBookKey = bookTocBookKey,
            bookChapters = bookProgressChapters,
            fallbackToc = chapterToc
        )
        binding.bookProgressBar.setProgressCompat(overallPct, true)
    }

    // endregion

    // region Helpers

    /** Prev/next for [chapterUrl]: the given links when usable, else neighbours from the TOC. */
    private fun resolveAdjacent(chapterUrl: String, prevUrl: String, nextUrl: String): Pair<String, String> {
        val key = normalizeCacheKey(chapterUrl)
        val prev = prevUrl.takeIf { it.isNotBlank() && normalizeCacheKey(it) != key }
            ?: findAdjacentTocUrl(chapterUrl, -1)
        val next = nextUrl.takeIf { it.isNotBlank() && normalizeCacheKey(it) != key }
            ?: findAdjacentTocUrl(chapterUrl, +1)
        return prev to next
    }

    private fun progressSubtitle(percent: Int): String = if (percent > 0) "$percent% read" else "Reader"

    private fun findAdjacentTocUrl(url: String, delta: Int): String =
        ReaderSessionController.findAdjacentTocUrl(url, delta, chapterToc)

    private fun normalizeCacheKey(url: String): String = ReaderSessionController.normalizeCacheKey(url)

    private fun extractBookKey(url: String): String = ReaderSessionController.extractBookKey(url)

    // endregion

    companion object {
        private const val CHAPTER_NAV_TIMEOUT_MS = 8000L
        private const val TOC_FALLBACK_DELAY_MS = 350L
        private const val PREFETCH_LOOKAHEAD = 3
    }
}
