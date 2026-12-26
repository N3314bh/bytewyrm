package app.libraryproxyreader.ui

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import app.libraryproxyreader.reader.ChapterPayload
import app.libraryproxyreader.reader.FastChapterFetch
import app.libraryproxyreader.reader.FetchedChapterResult
import app.libraryproxyreader.reader.HiddenLoadPurpose
import app.libraryproxyreader.reader.PendingProgress
import app.libraryproxyreader.reader.ReaderBlock
import app.libraryproxyreader.reader.ReaderNavState
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.reader.ReaderUiStateDeriver
import app.libraryproxyreader.reader.TocFetchGate
import app.libraryproxyreader.reader.TocEntry
import app.libraryproxyreader.util.Perf
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderScriptInjector
import java.util.concurrent.Executors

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
    private val navigator: AppNavigator,
    /** True while a silent sign-in owns the engine, so the reader must not navigate it. */
    private val isEngineReserved: () -> Boolean = { false }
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

    private val pendingProgress = PendingProgress()
    private val saveProgressRunnable = Runnable { flushProgress() }
    private val parseExecutor = Executors.newSingleThreadExecutor()

    // TOC request: waits for the engine to be idle, then holds off background navigation.
    private val tocGate = TocFetchGate()
    private var tocFetchUrl = ""
    private var tocFetchSent = false
    private var showTocWhenLoaded = false
    private val tocTimeoutRunnable = Runnable { tocGate.pendingBookKey?.let(::retryOrGiveUpToc) }
    private val tocFetchRunnable = object : Runnable {
        override fun run() {
            if (!tocGate.isPending) return
            if (engine.isBusy || isEngineReserved()) {
                handler.postDelayed(this, TOC_BUSY_RECHECK_MS)
                return
            }
            tocFetchSent = true
            handler.postDelayed(tocTimeoutRunnable, TOC_REQUEST_TIMEOUT_MS)
            engine.evaluate(ReaderScriptInjector.buildFetchBookTocScript(tocFetchUrl))
        }
    }

    // Loading / scrolling state
    private val preloadQueue = ArrayDeque<String>()
    private val chapterStyles = object : LinkedHashMap<String, CapturedPageStyle>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CapturedPageStyle>?): Boolean =
            size > MAX_CACHED_STYLE_CHAPTERS
    }
    private val bookStyles = object : LinkedHashMap<String, CapturedPageStyle>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CapturedPageStyle>?): Boolean =
            size > MAX_CACHED_STYLE_BOOKS
    }
    // Raw-file chapter fetching (see FastChapterFetch).
    private val fastFetch = FastChapterFetch()
    /** The last chapter loaded by navigation: what a fetched copy is checked against. */
    private var navigatedChapter: CachedChapter? = null
    private var verifyToken = 0L
    private var verifying: CachedChapter? = null
    /** After a failed check, the page gets a moment before the next one. */
    private var verifyNotBefore = 0L
    private val delayedPumpRunnable = Runnable { pumpPreloadQueue() }
    private val verifyTimeoutRunnable = Runnable {
        verifying?.let { recordCheckFailure(ReaderSessionController.bookIdentity(it.url)) }
        endVerification()
    }
    private var fetchFallbackRunnable: Runnable? = null
    /** A chapter the user asked to reload, which must go through a real page load. */
    private var navigateOnlyUrl = ""
    private var loadStartedAt = 0L

    private var userHasScrolled = false
    private var headingBlocksKey: Triple<String, List<TocEntry>, Int>? = null
    private var headingBlocksCache: List<Int> = emptyList()
    /** Content version and block of the heading last jumped to, until the user drags. */
    private var jumpedTo: Pair<Int, Int>? = null
    /**
     * The URL being opened while the blank placeholder block is on screen, which is not a chapter
     * and has no reading position.
     */
    private var placeholderUrl: String? = null
    private var isAppendingChapter = false
    private var isPrependingChapter = false
    private var pendingFragment: String? = null
    private var skipNextRestoreScroll = false
    private var requestTimeoutRunnable: Runnable? = null

    var isChapterNavLoading = false
        private set
    private val chapterNavTimeoutRunnable = Runnable {
        if (isChapterNavLoading) {
            isChapterNavLoading = false
            binding.progressBar.visibility = View.GONE
            updateChapterNavVisibility(state.currentUrl)
            showBookLoadFailed()
        }
    }

    private val isReading: Boolean get() = state.uiMode == UiMode.READER

    /**
     * False while nothing, or only the blank loading block, is on screen, and after a visible
     * sign-in has replaced the current URL with its own pages.
     */
    val hasContent: Boolean
        get() = placeholderUrl == null && state.currentUrl.isNotBlank() && adapter.hasChapter(state.currentUrl)

    /** Restores the toolbar's progress line after another screen replaced it. */
    fun showProgressSubtitle() {
        binding.toolbar.subtitle = progressSubtitle(state.currentScrollPercent)
    }

    fun setup() {
        setupRecyclerView()
        setupChapterNavBar()
    }

    fun release() {
        flushProgress()
        parseExecutor.shutdownNow()
        handler.removeCallbacksAndMessages(null)
        chapterStyles.clear()
        bookStyles.clear()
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
        rv.setItemViewCacheSize(OFFSCREEN_VIEW_CACHE)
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
                    jumpedTo = null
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
        binding.btnPrevChapter.setOnClickListener { onChapterArrow(-1) }
        binding.btnNextChapter.setOnClickListener { onChapterArrow(+1) }
    }

    private fun onChapterArrow(delta: Int) {
        if (isReading && jumpWithinFile(delta)) return
        val fileUrl = readingFileUrl()
        val target = if (
            fileUrl != null &&
            ReaderSessionController.canonicalChapterKey(fileUrl) !=
            ReaderSessionController.canonicalChapterKey(state.currentUrl)
        ) {
            val (domPrev, domNext) = chapterCache.linksFor(normalizeCacheKey(fileUrl))
            val (prev, next) = resolveAdjacent(fileUrl, domPrev, domNext)
            if (delta > 0) next else prev
        } else {
            val nav = deriveNavState()
            if (delta > 0) nav.nextUrl else nav.prevUrl
        }
        if (target.isNotBlank()) {
            openAdjacentChapter(target)
        } else {
            val end = if (delta > 0) "last" else "first"
            Toast.makeText(activity, "You are at the $end chapter", Toast.LENGTH_SHORT).show()
        }
    }

    /** Scrolls to the next or previous heading of a file that holds several chapters. */
    private fun jumpWithinFile(delta: Int): Boolean {
        val current = readingBlock() ?: return false
        if (delta < 0 && !binding.readerRecyclerView.canScrollVertically(-1)) return false
        val fileUrl = readingFileUrl() ?: return false
        val headings = headingBlocks(fileUrl) ?: return false
        val target = ReaderSessionController.findAdjacentPosition(headings, current, delta)
        Log.d(
            HiddenEngine.TAG,
            "chapterArrow delta=$delta headings=${headings.size} from=$current to=$target"
        )
        if (target == null) return false
        userHasScrolled = true
        jumpedTo = adapter.contentVersion to target
        layoutManager.scrollToPositionWithOffset(target, activity.dp(HEADING_OFFSET_DP))
        chrome.setReaderChromeVisible(true)
        return true
    }

    /**
     * Block positions of the headings in the current file when it holds several chapters, else
     * null. Cached because it is read on every scroll and searches every block.
     */
    private fun headingBlocks(url: String = state.currentUrl): List<Int>? {
        val key = Triple(url, chapterToc, adapter.contentVersion)
        if (key != headingBlocksKey) {
            headingBlocksKey = key
            val anchors = ReaderSessionController.findInFileChapterAnchors(url, chapterToc)
            headingBlocksCache = if (anchors.isEmpty()) {
                emptyList()
            } else {
                adapter.findAnchorPositions(url, anchors.map { Uri.decode(it) }).filter { it >= 0 }
            }
        }
        return headingBlocksCache.takeIf { it.isNotEmpty() }
    }

    /** The block under the line that a jumped-to heading is placed at. */
    private fun readingBlock(): Int? {
        val rv = binding.readerRecyclerView
        val line = rv.paddingTop + activity.dp(HEADING_OFFSET_DP)
        val view = (0 until rv.childCount).asSequence().map(rv::getChildAt).firstOrNull { it.bottom > line }
            ?: return null
        val found = rv.getChildAdapterPosition(view).takeIf { it != RecyclerView.NO_POSITION } ?: return null
        // At the end of the list a short last section can't be scrolled up to the line.
        val target = jumpedTo?.takeIf { it.first == adapter.contentVersion }?.second
        return if (target != null && target > found && !rv.canScrollVertically(1)) target else found
    }

    /** The TOC entry whose heading the user is under, or -1 if that can't be told. */
    private fun readingTocIndex(): Int {
        if (!isReading || placeholderUrl != null) return -1
        val current = readingBlock() ?: return -1
        val fileUrl = readingFileUrl() ?: return -1
        val file = ReaderSessionController.canonicalChapterKey(fileUrl)
        val anchors = chapterToc.map { Uri.decode(it.url.substringAfter('#', "")) }
        val positions = adapter.findAnchorPositions(fileUrl, anchors).mapIndexed { index, position ->
            val inFile = ReaderSessionController.canonicalChapterKey(chapterToc[index].url) == file
            if (inFile) position else -1
        }
        return ReaderSessionController.findReadingTocIndex(positions, current)
    }

    /**
     * The file under the reading line. Not always state.currentUrl, which follows the top block
     * and so can still be the previous file.
     */
    private fun readingFileUrl(): String? =
        readingBlock()?.let { adapter.currentBlocks().getOrNull(it)?.chapterUrl }

    /**
     * Progress through the current chapter of a multi-chapter file, or null before layout. Uses
     * state.currentUrl like the title does; a reading line already in the next file counts as the
     * end of this one.
     */
    private fun sectionPercent(headings: List<Int>): Int? {
        val current = readingBlock() ?: return null
        val first = adapter.findChapterStartPosition(state.currentUrl)
        val last = adapter.findChapterEndPosition(state.currentUrl)
        if (first < 0) return null
        return ReaderSessionController.computeSectionProgress(
            headings = headings,
            current = current.coerceIn(first, last),
            lastVisible = layoutManager.findLastVisibleItemPosition(),
            firstBlock = first,
            lastBlock = last
        )
    }

    private fun openAdjacentChapter(url: String) {
        skipNextRestoreScroll = true
        navigator.readUrl(url)
    }

    // endregion

    // region Mode transitions

    /** Called by MainActivity whenever it switches to a non-reader mode. */
    fun onLeaveReader() {
        flushProgress()
        binding.progressBar.visibility = View.GONE
        handler.removeCallbacks(chapterNavTimeoutRunnable)
        cancelRequestTimeout()
        isChapterNavLoading = false
        skipNextRestoreScroll = false
        preloadQueue.clear()
        if (engine.activePurpose != HiddenLoadPurpose.IDLE) {
            engine.cancel()
        }
        isAppendingChapter = false
        isPrependingChapter = false
        cancelTocFetch()
        cancelFetchFallback()
        endVerification()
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
        if (isReading && isChapterNavLoading) {
            // The current URL may still be the previous book's: open once the chapter is shown.
            showTocWhenLoaded = true
            binding.progressBar.visibility = View.VISIBLE
            return
        }
        if (isReading && !hasOfficialTocFor(state.currentUrl)) {
            // Not loaded yet (or an earlier request failed): fetch it now and open when it lands.
            loadBookTocIfNeeded(state.currentUrl, userRequested = true)
            if (tocGate.isPending) {
                showTocWhenLoaded = true
                binding.progressBar.visibility = View.VISIBLE
                return
            }
        }
        openTocSheet()
    }

    /** Shows the official TOC, or failing that the links scraped from the page. */
    private fun openTocSheet() {
        if (chapterToc.isEmpty()) {
            Toast.makeText(activity, "Couldn't load the table of contents. Tap Contents to retry.", Toast.LENGTH_SHORT).show()
            return
        }
        // The URL only names the file; where the user is within it decides the highlight.
        val reading = readingTocIndex()
        val nav = deriveNavState(chapterToc.getOrNull(reading)?.url ?: state.currentUrl)
        TocSheet.show(
            activity = activity,
            entries = chapterToc,
            activeIndex = if (reading >= 0) reading else nav.activeTocIndex,
            subtitle = nav.tocSubtitle,
            onSelect = { entry ->
                // Without an anchor the entry means the top of its file, not the saved place.
                if ('#' !in entry.url && adapter.hasChapter(entry.url)) {
                    userHasScrolled = true
                    jumpedTo = null
                    layoutManager.scrollToPositionWithOffset(adapter.findChapterStartPosition(entry.url), 0)
                } else {
                    navigator.openUrl(entry.url)
                }
            }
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
        if (isEngineReserved()) return
        flushProgress()
        val key = normalizeCacheKey(url)
        if (isReading && fragment != null && adapter.hasChapter(key)) {
            userHasScrolled = true
            scrollToAnchor(key, fragment, fallbackToChapterStart = true)
            return
        }
        // Still on the loading block: Reload should now retry this URL.
        if (placeholderUrl != null) showBookLoadingPlaceholder(url)

        val isBookOverview = ReaderSessionController.isBookOverviewUrl(url)
        val switchingBook = state.currentUrl.isNotBlank() &&
            extractBookKey(url) != extractBookKey(state.currentUrl)
        if (switchingBook) {
            // Still loading means this is the same open (overview -> start chapter): keep the tap.
            val keepTocRequest = showTocWhenLoaded && isChapterNavLoading
            resetForNewBook()
            showTocWhenLoaded = keepTocRequest
        }
        prepareForNavigation(fragment)
        preloadQueue.clear()
        if (!isChapterNavLoading) showTocWhenLoaded = false

        if (!isBookOverview) {
            val cached = chapterCache[key]
            if (cached != null) {
                // Instant chapter switch from the prefetch cache. Cancel any in-flight hidden
                // load so a late extraction can't overwrite this chapter or snap back.
                // A preload of a neighbouring chapter is still useful: let it finish.
                val (prev, next) = resolveAdjacent(cached.url, cached.prevUrl, cached.nextUrl)
                val loading = ReaderSessionController.canonicalChapterKey(engine.activeUrl.orEmpty())
                val keepPreload = engine.activePurpose == HiddenLoadPurpose.PRELOAD && loading.isNotBlank() &&
                    listOf(prev, next).any { ReaderSessionController.canonicalChapterKey(it) == loading }
                if (!keepPreload) {
                    cancelRequestTimeout()
                    engine.cancel()
                }
                displayCachedChapter(cached, fragment)
                return
            }
        }

        val upgradedPreload = !isBookOverview && engine.upgradeActivePreloadTo(HiddenLoadPurpose.DISPLAY, url)
        if (!upgradedPreload) {
            beginEngineLoad(HiddenLoadPurpose.DISPLAY, url)
        } else {
            engine.activeToken?.let { scheduleRequestTimeout(it, HiddenLoadPurpose.DISPLAY) }
        }
        if (switchingBook || state.currentUrl.isBlank()) {
            showBookLoadingPlaceholder(url)
        }
        if (!isReading) {
            navigator.setUiMode(UiMode.READER)
        }
        // Keep the native reader visible while the hidden engine fetches the chapter.
        setChapterNavLoading(true)
        binding.progressBar.visibility = View.VISIBLE

        if (isBookOverview) {
            engine.loadUrl(url)
        } else if (!upgradedPreload) {
            loadChapter(url, HiddenLoadPurpose.DISPLAY)
        }
    }

    private fun resetForNewBook() {
        cancelTocFetch()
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
        placeholderUrl = url
        adapter.setBlocks(listOf(ReaderBlock.Paragraph(chapterUrl = url, html = "")))
    }

    /** Explains the blank loading block when a new book couldn't be opened. */
    private fun showBookLoadFailed() {
        val url = placeholderUrl ?: return
        val message = "<i>Couldn't open this book. Choose Reload in the menu to try again.</i>"
        adapter.setBlocks(listOf(ReaderBlock.Paragraph(chapterUrl = url, html = message)))
    }

    private fun displayCachedChapter(chapter: CachedChapter, fragmentOverride: String? = null) {
        flushProgress()
        state.currentUrl = chapter.url
        state.currentTitle = chapter.title.ifBlank { state.currentTitle }
        // Store raw DOM prev/next links; resolve against official TOC on read.
        prevChapterUrl = chapter.prevUrl
        nextChapterUrl = chapter.nextUrl
        val (resolvedPrev, resolvedNext) = resolveAdjacent(chapter.url, chapter.prevUrl, chapter.nextUrl)

        // Use the chapter URL (not just the origin) as the base so relative links like
        // ch01.html and images/fig1.png resolve inside /library/view/<book>/<isbn>/.
        val baseUrl = chapter.url.substringBefore("#")
        val targetFragment = fragmentOverride ?: pendingFragment
        pendingFragment = null
        userHasScrolled = false
        isAppendingChapter = false
        isPrependingChapter = false

        val blocks = blocksFor(chapter, baseUrl, state.currentTitle)
        binding.readerRecyclerView.setBackgroundColor(adapter.currentPalette().background)
        placeholderUrl = null
        adapter.setBlocks(blocks)
        setChapterNavLoading(false)
        binding.progressBar.visibility = View.GONE
        navigator.setUiMode(UiMode.READER)
        binding.toolbar.title = state.currentTitle
        val saved = db.getRestorePercent(chapter.url)
        state.currentScrollPercent = saved
        binding.toolbar.subtitle = progressSubtitle(saved)
        db.recordHistory(chapter.url, state.currentTitle, saved)
        prefs.lastUrl = chapter.url

        when {
            !targetFragment.isNullOrBlank() -> scrollToAnchor(baseUrl, targetFragment, fallbackToChapterStart = true)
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
        loadBookTocIfNeeded(chapter.url, userRequested = showTocWhenLoaded)
        if (showTocWhenLoaded && !tocGate.isPending) {
            showTocWhenLoaded = false
            openTocSheet()
        } else if (showTocWhenLoaded) {
            binding.progressBar.visibility = View.VISIBLE
        }
        updateChapterNavVisibility(chapter.url)
        updateBookProgressBar(chapter.url, saved)
        navigator.updateBookmarkIcon()
        prefetchAroundCurrent()
    }

    private fun loadBookTocIfNeeded(chapterUrl: String, userRequested: Boolean = false) {
        val bookKey = extractBookKey(chapterUrl)
        if (!bookKey.contains("/library/view/") || bookKey == bookTocBookKey) return
        // Hydrate the persisted TOC immediately so the book progress bar and TOC never
        // flash or fall back to single-chapter percent.
        db.getBookToc(bookKey)?.let { cachedTocJson ->
            onBookTocFetched(cachedTocJson, persist = false)
        }
        if (bookKey == bookTocBookKey || !tocGate.begin(bookKey, userRequested)) return
        tocFetchUrl = chapterUrl
        // Give the passive TOC observer a head start; then fall back to a single read-only
        // GET if the page didn't request /table-of-contents/ on its own.
        scheduleTocFetch(TOC_FALLBACK_DELAY_MS)
    }

    private fun scheduleTocFetch(delayMs: Long) {
        tocFetchSent = false
        handler.removeCallbacks(tocFetchRunnable)
        handler.removeCallbacks(tocTimeoutRunnable)
        handler.postDelayed(tocFetchRunnable, delayMs)
    }

    /** The engine page couldn't fetch the TOC of [bookKey]. */
    fun onBookTocFailed(bookKey: String) {
        if (tocGate.pendingBookKey != bookKey || !tocFetchSent) return
        retryOrGiveUpToc(bookKey)
    }

    private fun retryOrGiveUpToc(bookKey: String) {
        if (tocGate.retryAfterFailure(bookKey)) {
            scheduleTocFetch(TOC_RETRY_DELAY_MS)
        } else {
            tocGate.giveUp()
            finishTocFetch()
        }
    }

    private fun cancelTocFetch() {
        handler.removeCallbacks(tocFetchRunnable)
        handler.removeCallbacks(tocTimeoutRunnable)
        tocGate.reset()
        if (showTocWhenLoaded && !isChapterNavLoading) binding.progressBar.visibility = View.GONE
        showTocWhenLoaded = false
    }

    /** The TOC arrived or we gave up: open it if requested and resume background loading. */
    private fun finishTocFetch() {
        val openSheet = showTocWhenLoaded
        cancelTocFetch()
        if (!isReading) return
        if (isChapterNavLoading) {
            showTocWhenLoaded = openSheet
            return
        }
        if (openSheet) openTocSheet()
        checkContinuousChapterBoundary(allowAppend = true, allowPrepend = false)
        prefetchAroundCurrent()
    }

    // endregion

    // region Links & anchors

    private fun onLinkClicked(chapterUrl: String, linkUrl: String) {
        if (linkUrl.isBlank()) return
        if (linkUrl.startsWith("#")) {
            userHasScrolled = true
            scrollToAnchor(chapterUrl, linkUrl.removePrefix("#"))
            return
        }
        val parsed = Uri.parse(linkUrl)
        val linkHost = parsed.host?.lowercase().orEmpty()
        val frag = parsed.fragment?.takeIf { it.isNotBlank() }
        when {
            isReading && frag != null && normalizeCacheKey(linkUrl) == normalizeCacheKey(state.currentUrl) -> {
                userHasScrolled = true
                scrollToAnchor(state.currentUrl, frag)
            }
            UrlUtils.isOreillyHost(linkHost) -> navigator.openUrl(linkUrl)
            UrlUtils.isHttpUrl(linkUrl) -> navigator.openExternalUrl(linkUrl)
        }
    }

    private fun scrollToAnchor(
        chapterUrl: String,
        anchorId: String,
        fallbackToChapterStart: Boolean = false
    ) {
        val pos = adapter.findAnchorPosition(chapterUrl, anchorId, restrictToChapter = fallbackToChapterStart)
        jumpedTo = null
        if (pos >= 0) {
            jumpedTo = adapter.contentVersion to pos
            layoutManager.scrollToPositionWithOffset(pos, activity.dp(HEADING_OFFSET_DP))
            return
        }
        if (fallbackToChapterStart) {
            val start = adapter.findChapterStartPosition(chapterUrl)
            layoutManager.scrollToPositionWithOffset(if (start >= 0) start else 0, 0)
        }
    }

    // endregion

    // region Continuous scrolling

    private fun onReaderScrolled(dy: Int) {
        if (!isReading || placeholderUrl != null || adapter.itemCount == 0) return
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
            if (pendingProgress.record(state.currentUrl, chapterPct)) {
                handler.postDelayed(saveProgressRunnable, PROGRESS_SAVE_DELAY_MS)
            }
        }

        // A chapter inside a large file can move several percent while the file's figure doesn't.
        if (headingBlocks() != null) {
            val subtitle = progressSubtitle(state.currentScrollPercent)
            if (binding.toolbar.subtitle?.toString() != subtitle) binding.toolbar.subtitle = subtitle
        }

        // Direction-gated continuous inter-chapter scrolling (handles dy == 0 edge cases too).
        checkContinuousChapterBoundary(
            allowAppend = userHasScrolled && dy >= 0,
            allowPrepend = userHasScrolled && dy <= 0
        )
    }

    private fun checkContinuousChapterBoundary(allowAppend: Boolean, allowPrepend: Boolean) {
        if (!isReading || placeholderUrl != null) return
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
                val handled = adapter.lastChapterUrl()?.takeIf { it.isNotBlank() }?.let {
                    requestAdjacentChapter(it, isNext = true)
                } ?: false
                if (handled) return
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

    /**
     * Appends (or prepends) the chapter after (or before) [anchorUrl], from cache or via the engine.
     * Returns true if work was started or completed, false if there was nothing to load.
     */
    private fun requestAdjacentChapter(anchorUrl: String, isNext: Boolean): Boolean {
        if (!isReading || isEngineReserved()) return false
        // Do not let scrolling cancel a user-initiated DISPLAY load or a competing adjacent load.
        val active = engine.activePurpose
        if (active == HiddenLoadPurpose.DISPLAY ||
            active == HiddenLoadPurpose.APPEND ||
            active == HiddenLoadPurpose.PREPEND
        ) {
            return false
        }
        val anchorKey = normalizeCacheKey(anchorUrl)
        val delta = if (isNext) +1 else -1
        val domCandidate = if (isNext) {
            chapterCache.linksFor(anchorKey).second.ifBlank {
                if (anchorKey == normalizeCacheKey(state.currentUrl)) nextChapterUrl else ""
            }
        } else {
            chapterCache.linksFor(anchorKey).first.ifBlank {
                if (anchorKey == normalizeCacheKey(state.currentUrl)) prevChapterUrl else ""
            }
        }
        val rawTarget = ReaderSessionController.resolveAdjacentChapterUrl(
            currentUrl = anchorKey,
            delta = delta,
            toc = chapterToc,
            domCandidate = domCandidate,
            hasOfficialToc = hasOfficialTocFor(anchorKey),
            activeOrigin = prefs.lastOreillyOrigin
        )
        val targetKey = normalizeCacheKey(rawTarget)
        if (targetKey.isBlank() || targetKey == anchorKey || adapter.hasChapter(targetKey)) {
            setAdjacentLoading(isNext, false)
            return false
        }

        Log.d(
            HiddenEngine.TAG,
            "continuousReq isNext=$isNext anchor=$anchorKey target=$targetKey cached=${chapterCache.containsKey(targetKey)} has=${adapter.hasChapter(targetKey)} activePurpose=${engine.activePurpose} activeUrl=${engine.activeUrl}"
        )
        val cached = chapterCache[targetKey]
        if (cached == null && tocGate.isPending) {
            // finishTocFetch() re-checks the boundary.
            setAdjacentLoading(isNext, false)
            return false
        }
        if (cached != null) {
            setAdjacentLoading(isNext, true)
            if (isNext) appendChapter(cached) else prependChapter(cached)
            prefetchAroundCurrent()
            return true
        } else {
            val purpose = if (isNext) HiddenLoadPurpose.APPEND else HiddenLoadPurpose.PREPEND
            setAdjacentLoading(isNext, true)
            // If the engine is already preloading this exact chapter, just upgrade its purpose.
            if (engine.upgradeActivePreloadTo(purpose, targetKey)) {
                engine.activeToken?.let { scheduleRequestTimeout(it, purpose) }
                return true
            }
            beginEngineLoad(purpose, targetKey)
            loadChapter(targetKey, purpose)
            return true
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
        // scrollToPositionWithOffset measures from after paddingTop, so subtract it here.
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
        val topOffset = if (firstVisible != RecyclerView.NO_POSITION) {
            (layoutManager.findViewByPosition(firstVisible)?.top ?: 0) - binding.readerRecyclerView.paddingTop
        } else 0
        val blocks = parseChapterBlocks(key, chapter)
        adapter.prependBlocks(blocks)
        if (firstVisible != RecyclerView.NO_POSITION) {
            layoutManager.scrollToPositionWithOffset(firstVisible + blocks.size, topOffset)
        }
    }

    private fun parseChapterBlocks(key: String, chapter: CachedChapter): List<ReaderBlock> =
        blocksFor(chapter, key, chapter.title)

    private fun blocksFor(chapter: CachedChapter, url: String, title: String): List<ReaderBlock> =
        chapterCache.parsedFor(chapter, url, title)
            ?: Perf.time("parse chapter (UI)") { parse(chapter, url, title) }

    private fun parse(chapter: CachedChapter, url: String, title: String): List<ReaderBlock> =
        ChapterHtmlParser.parse(
            chapterUrl = url,
            chapterTitle = title,
            rawHtml = chapter.html,
            includeChapterMarker = true
        )

    /** Parses a preloaded chapter off the UI thread so turning to it doesn't stall. */
    private fun parseAhead(chapter: CachedChapter) {
        // Without its own title the chapter is shown under another one: parse it then.
        if (chapter.title.isBlank() || parseExecutor.isShutdown) return
        val url = normalizeCacheKey(chapter.url)
        parseExecutor.execute {
            runCatching { parse(chapter, url, chapter.title) }
                .onSuccess { blocks ->
                    handler.post { chapterCache.attachParsed(chapter, url, chapter.title, blocks) }
                }
                .onFailure { Log.w(HiddenEngine.TAG, "Failed to parse chapter ahead", it) }
        }
    }

    /** Writes the latest scroll position now, before anything reads or replaces it. */
    fun flushProgress() {
        handler.removeCallbacks(saveProgressRunnable)
        pendingProgress.take()?.let { (url, percent) -> db.updateScrollProgress(url, percent) }
    }

    private fun onActiveChapterChanged(url: String, title: String, percent: Int) {
        if (!isReading || url.isBlank()) return
        flushProgress()
        val key = normalizeCacheKey(url)
        state.currentUrl = key
        if (title.isNotBlank()) state.currentTitle = title
        state.currentScrollPercent = percent

        val (domPrev, domNext) = chapterCache.linksFor(key)
        prevChapterUrl = domPrev
        nextChapterUrl = domNext

        binding.toolbar.title = state.currentTitle
        binding.toolbar.subtitle = progressSubtitle(percent)
        prefs.lastUrl = key
        db.recordHistory(key, state.currentTitle, percent)
        loadBookTocIfNeeded(key)
        updateChapterNavVisibility(key)
        updateBookProgressBar(key, percent)
        navigator.updateBookmarkIcon()
        prefetchAroundCurrent()
    }

    // endregion

    // region Prefetching

    /**
     * Preloads the neighbours of the chapter being read. The cache only holds that chapter and
     * those two, so loading around any other chapter would evict one of them.
     */
    private fun prefetchAroundCurrent() {
        val current = state.currentUrl
        if (current.isBlank()) return
        val (domPrev, domNext) = chapterCache.linksFor(current)
        val (prev, next) = resolveAdjacent(current, domPrev, domNext)
        preloadQueue.clear()
        // Touch the three we want, current last, so anything else is evicted first.
        listOf(prev, next, current).forEach { chapterCache[it] }

        val activeOrigin = prefs.lastOreillyOrigin
        val currentCanonical = ReaderSessionController.canonicalChapterKey(current)
        val activeCanonical = engine.activeUrl?.let(ReaderSessionController::canonicalChapterKey)
        for (target in listOf(next, prev)) {
            val normalized = normalizeCacheKey(target)
            val key = if (activeOrigin.isNotBlank()) {
                ReaderSessionController.rewriteToActiveOrigin(normalized, activeOrigin)
            } else {
                normalized
            }
            val keyCanonical = ReaderSessionController.canonicalChapterKey(key)
            if (key.isNotBlank() && keyCanonical != currentCanonical && keyCanonical != activeCanonical &&
                !chapterCache.containsKey(key)
            ) {
                preloadQueue.addLast(key)
            }
        }
        pumpPreloadQueue()
    }

    private fun isNeighbourOfCurrent(url: String): Boolean {
        val (domPrev, domNext) = chapterCache.linksFor(state.currentUrl)
        val (prev, next) = resolveAdjacent(state.currentUrl, domPrev, domNext)
        val wanted = ReaderSessionController.canonicalChapterKey(url)
        return listOf(prev, next).any { ReaderSessionController.canonicalChapterKey(it) == wanted }
    }

    private fun pumpPreloadQueue() {
        if (!isReading || engine.isBusy || tocGate.isPending || isEngineReserved()) return
        if (verifying != null || fastFetch.isPaused(SystemClock.elapsedRealtime())) return
        if (startVerification()) return
        while (preloadQueue.isNotEmpty()) {
            val nextKey = preloadQueue.removeFirst()
            if (chapterCache.containsKey(nextKey)) continue
            beginEngineLoad(HiddenLoadPurpose.PRELOAD, nextKey)
            loadChapter(nextKey, HiddenLoadPurpose.PRELOAD)
            return
        }
    }

    // endregion

    // region Raw-file fetching

    /** Loads [url] for the active request: by fetching its file if the book allows, else by navigating. */
    private fun loadChapter(url: String, purpose: HiddenLoadPurpose) {
        loadStartedAt = SystemClock.elapsedRealtime()
        val token = engine.activeToken
        // A TOC subsection's #fragment must not end up in the chapter's stored URL.
        val target = normalizeCacheKey(url)
        val apiPath = FastChapterFetch.filesApiPath(target)
        val bookId = ReaderSessionController.bookIdentity(target)
        val navigateOnly = target == navigateOnlyUrl
        if (navigateOnly) navigateOnlyUrl = ""
        if (token == null || apiPath == null || navigateOnly || !prefs.fastChapterFetchEnabled ||
            !fastFetch.isTrusted(bookId) || fastFetch.isPaused(loadStartedAt) ||
            !isInOfficialToc(target) || !isEngineOnChapterOf(target)
        ) {
            fastFetch.distrust(bookId)
            engine.navigate(target, purpose)
            return
        }
        val fallback = Runnable { fallBackToNavigation(token, target, "timed out") }
        fetchFallbackRunnable = fallback
        handler.postDelayed(fallback, FAST_FETCH_TIMEOUT_MS)
        engine.evaluate(ReaderScriptInjector.buildFetchChapterScript(target, apiPath, token))
    }

    private fun fallBackToNavigation(token: Long, url: String, reason: String, countFailure: Boolean = true) {
        cancelFetchFallback()
        if (engine.activeToken != token) return
        Log.w(HiddenEngine.TAG, "Chapter fetch failed ($reason); navigating to $url")
        val bookId = ReaderSessionController.bookIdentity(url)
        if (countFailure) fastFetch.recordFailure(bookId)
        fastFetch.distrust(bookId)
        engine.navigate(url, engine.activePurpose)
    }

    private fun cancelFetchFallback() {
        fetchFallbackRunnable?.let(handler::removeCallbacks)
        fetchFallbackRunnable = null
    }

    /** True if the engine page is a chapter of the same book and origin as [url]. */
    private fun isEngineOnChapterOf(url: String): Boolean {
        val page = engine.pageUrl
        return FastChapterFetch.filesApiPath(page) != null &&
            UrlUtils.hostOf(page) == UrlUtils.hostOf(url) &&
            ReaderSessionController.bookIdentity(page) == ReaderSessionController.bookIdentity(url)
    }

    private fun tocEntryFor(url: String): TocEntry? {
        val key = ReaderSessionController.canonicalChapterKey(url)
        return chapterToc.firstOrNull { ReaderSessionController.canonicalChapterKey(it.url) == key }
    }

    private fun isInOfficialToc(url: String): Boolean = hasOfficialTocFor(url) && tocEntryFor(url) != null

    /** Fetches the chapter the engine is on, to check that fetching this book gives the same result. */
    private fun startVerification(): Boolean {
        if (!prefs.fastChapterFetchEnabled) return false
        val reference = navigatedChapter ?: return false
        val bookId = ReaderSessionController.bookIdentity(reference.url)
        if (!fastFetch.needsVerification(bookId) || !isInOfficialToc(reference.url)) return false
        if (!isEngineOnChapterOf(reference.url) || ReaderSessionController.canonicalChapterKey(engine.pageUrl) !=
            ReaderSessionController.canonicalChapterKey(reference.url)
        ) return false
        // Fetched chapters carry no page links, so a page outside the TOC would be skipped.
        if (FastChapterFetch.linksUnlistedPage(reference, chapterToc.map { it.url })) {
            fastFetch.reject(bookId)
            navigatedChapter = null
            return false
        }
        val apiPath = FastChapterFetch.filesApiPath(reference.url) ?: return false
        val wait = verifyNotBefore - SystemClock.elapsedRealtime()
        if (wait > 0) {
            // Preloading waits too: navigating now would replace the page to be checked.
            handler.removeCallbacks(delayedPumpRunnable)
            handler.postDelayed(delayedPumpRunnable, wait)
            return true
        }
        // Negative, so it can never match an engine request token.
        verifyToken = minOf(verifyToken, 0L) - 1
        verifying = reference
        handler.postDelayed(verifyTimeoutRunnable, FAST_FETCH_TIMEOUT_MS)
        engine.evaluate(ReaderScriptInjector.buildFetchChapterScript(reference.url, apiPath, verifyToken))
        return true
    }

    private fun recordCheckFailure(bookId: String) {
        fastFetch.recordFailure(bookId)
        verifyNotBefore = SystemClock.elapsedRealtime() + VERIFY_RETRY_DELAY_MS
    }

    private fun endVerification() {
        if (verifying == null) return
        handler.removeCallbacks(verifyTimeoutRunnable)
        verifying?.let {
            // Once the book is decided, the reference copy isn't needed.
            if (!fastFetch.needsVerification(ReaderSessionController.bookIdentity(it.url))) navigatedChapter = null
        }
        verifying = null
        handler.post { pumpPreloadQueue() }
    }

    private fun finishVerification(reference: CachedChapter, result: FetchedChapterResult, rawJson: String) {
        handler.removeCallbacks(verifyTimeoutRunnable)
        val bookId = ReaderSessionController.bookIdentity(reference.url)
        val signature = FastChapterFetch.signature(result.marked, result.sheets)
        if (result.failed) {
            when {
                FastChapterFetch.isThrottled(result.status) -> fastFetch.pause(SystemClock.elapsedRealtime())
                result.retryable || FastChapterFetch.isTransient(result.status) -> recordCheckFailure(bookId)
                else -> fastFetch.reject(bookId)
            }
            Log.w(HiddenEngine.TAG, "Chapter fetch check failed for $bookId: ${result.error}")
            endVerification()
        } else if (signature == null || parseExecutor.isShutdown) {
            fastFetch.reject(bookId)
            endVerification()
        } else {
            // Parsing two chapters is too slow for the UI thread.
            val token = verifyToken
            val excerpts = Perf.enabled
            parseExecutor.execute {
                val difference = runCatching {
                    val fetched = EnginePayloads.parseChapter(rawJson).toCachedChapter()
                    FastChapterFetch.firstDifference(reference, fetched, excerpts)
                }.getOrElse { it.toString() }
                handler.post {
                    // A navigation meanwhile ended this check.
                    if (verifying !== reference || verifyToken != token) return@post
                    if (difference == null) {
                        Log.d(HiddenEngine.TAG, "Chapter fetch enabled for $bookId")
                        fastFetch.trust(bookId, signature)
                    } else {
                        Log.w(HiddenEngine.TAG, "Chapter fetch differs for $bookId, $difference")
                        fastFetch.reject(bookId)
                    }
                    endVerification()
                }
            }
        }
    }

    /** A raw-file fetch finished, either for the active request or for a verification. */
    fun onChapterFetched(rawJson: String) {
        runCatching {
            val result = EnginePayloads.parseFetchResult(rawJson)
            val reference = verifying
            if (reference != null && result.token == verifyToken) {
                finishVerification(reference, result, rawJson)
                return
            }
            if (result.token != engine.activeToken || fetchFallbackRunnable == null) return
            val url = engine.activeUrl ?: return
            val bookId = ReaderSessionController.bookIdentity(url)
            if (result.failed && FastChapterFetch.isThrottled(result.status)) {
                fastFetch.pause(SystemClock.elapsedRealtime())
                preloadQueue.clear()
                // Only a chapter the user is waiting for is worth another request now.
                if (engine.activePurpose == HiddenLoadPurpose.PRELOAD) {
                    cancelFetchFallback()
                    cancelRequestTimeout()
                    engine.clearRequest()
                    return
                }
            }
            if (result.failed) {
                val throttled = FastChapterFetch.isThrottled(result.status)
                fallBackToNavigation(result.token, url, result.error, countFailure = !throttled)
                return
            }
            val signature = FastChapterFetch.signature(result.marked, result.sheets)
            if (signature == null || !fastFetch.knowsSheets(bookId, signature)) {
                fallBackToNavigation(result.token, url, "unlike the checked chapter", countFailure = false)
                return
            }
            cancelFetchFallback()
            fastFetch.recordSuccess(bookId)
            // Prev/next stay blank: the official TOC supplies them.
            val payload = EnginePayloads.parseChapter(rawJson)
            val title = ChapterHtmlParser.cleanChapterTitle(tocEntryFor(url)?.title.orEmpty())
            Perf.report("chapter load (fetch)", SystemClock.elapsedRealtime() - loadStartedAt)
            handleChapter(payload.copy(title = title))
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle fetched chapter", it) }
    }

    // endregion

    // region Engine events

    /** The engine extracted a chapter from the page it loaded. */
    fun onChapterExtracted(rawJson: String) {
        runCatching {
            val payload = Perf.time("decode chapter JSON (UI)") { EnginePayloads.parseChapter(rawJson) }
            handleChapter(payload, navigated = true)
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle extracted chapter", it) }
    }

    private fun handleChapter(payload: ChapterPayload, navigated: Boolean = false) {
        val url = payload.url
        val key = normalizeCacheKey(url)
        val purpose = if (isReading) engine.activePurpose else HiddenLoadPurpose.DISPLAY
        val isSilent = purpose != HiddenLoadPurpose.DISPLAY
        val title = payload.title.ifBlank { if (isSilent) "" else state.currentTitle }

        // Reject stale extractions from a previously loaded book or chapter so we never
        // display or cache the wrong chapter under the newly requested URL.
        if (purpose == HiddenLoadPurpose.DISPLAY && !engine.session.shouldAcceptDisplayExtraction(url)) {
            return
        }
        val isBackground = purpose == HiddenLoadPurpose.APPEND ||
            purpose == HiddenLoadPurpose.PREPEND ||
            purpose == HiddenLoadPurpose.PRELOAD
        if (isBackground && !engine.session.shouldAcceptBackgroundExtraction(url)) {
            return
        }

        // Drop unsolicited/late IDLE extractions instead of letting them overwrite cached entries or TOC.
        if (purpose == HiddenLoadPurpose.IDLE) {
            Log.d(HiddenEngine.TAG, "Dropping IDLE extraction for $url")
            return
        }

        if (payload.html.isBlank()) {
            cancelRequestTimeout()
            engine.clearRequest()
            if (isSilent) {
                when (purpose) {
                    HiddenLoadPurpose.APPEND -> isAppendingChapter = false
                    HiddenLoadPurpose.PREPEND -> isPrependingChapter = false
                    else -> Unit
                }
                pumpPreloadQueue()
            } else {
                skipNextRestoreScroll = false
                setChapterNavLoading(false)
                binding.progressBar.visibility = View.GONE
                showBookLoadFailed()
                Toast.makeText(activity, "Chapter content was empty. Tap again to retry.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (!isSilent) {
            prevChapterUrl = payload.prevUrl
            nextChapterUrl = payload.nextUrl
        }

        if (!hasOfficialTocFor(url) && payload.toc.isNotEmpty() && (!isSilent || chapterToc.isEmpty())) {
            chapterToc = payload.toc
        }

        // A preload the reader has moved away from would push a neighbour out of the cache.
        if (purpose == HiddenLoadPurpose.PRELOAD && !isNeighbourOfCurrent(key)) {
            cancelRequestTimeout()
            engine.clearRequest()
            pumpPreloadQueue()
            return
        }

        val chapter = payload.toCachedChapter(titleOverride = title)
        if (navigated) {
            if (prefs.fastChapterFetchEnabled && fastFetch.needsVerification(ReaderSessionController.bookIdentity(url))) {
                navigatedChapter = chapter
            }
            Perf.report("chapter load (navigate)", SystemClock.elapsedRealtime() - loadStartedAt)
        }
        chapterCache[key] = chapter
        cancelRequestTimeout()
        when (purpose) {
            HiddenLoadPurpose.APPEND -> {
                engine.clearRequest()
                appendChapter(chapter)
                prefetchAroundCurrent()
            }
            HiddenLoadPurpose.PREPEND -> {
                engine.clearRequest()
                prependChapter(chapter)
                prefetchAroundCurrent()
            }
            HiddenLoadPurpose.PRELOAD -> {
                engine.clearRequest()
                parseAhead(chapter)
                pumpPreloadQueue()
            }
            HiddenLoadPurpose.IDLE -> Unit
            HiddenLoadPurpose.DISPLAY -> {
                engine.clearRequest()
                displayCachedChapter(chapter)
            }
        }
    }

    /** A chapter was fetched in the background without navigating the engine. */
    fun onChapterPrefetched(rawJson: String) {
        runCatching {
            val payload = Perf.time("decode chapter JSON (UI)") { EnginePayloads.parseChapter(rawJson) }
            if (payload.url.isBlank() || payload.failed || payload.html.isBlank()) return
            val chapter = payload.toCachedChapter()
            chapterCache[normalizeCacheKey(payload.url)] = chapter
            parseAhead(chapter)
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
            val wasPending = tocGate.pendingBookKey == bookKey

            bookTocBookKey = bookKey
            bookProgressChapters = chapters
            // Prefer the official TOC (including subsections) over the sparse DOM-scraped list.
            chapterToc = chapters.map {
                TocEntry(title = it.title, url = it.url, isSub = it.depth > 0, depth = it.depth)
            }
            updateBookProgressBar(state.currentUrl, state.currentScrollPercent)
            if (isReading) {
                if (!isChapterNavLoading && placeholderUrl == null) {
                    binding.toolbar.subtitle = progressSubtitle(state.currentScrollPercent)
                }
                updateChapterNavVisibility(state.currentUrl)
                if (!wasPending) checkContinuousChapterBoundary(allowAppend = true, allowPrepend = false)
            }
            if (wasPending) finishTocFetch()
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to handle book TOC", it) }
    }

    /**
     * The overview page [pageUrl] resolved to its first chapter ([startUrl], blank if none).
     * Reports from a book the user has since left are ignored: its page can outlive the request.
     */
    fun onBookStartUrlResolved(startUrl: String, pageUrl: String) {
        if (engine.activePurpose != HiddenLoadPurpose.DISPLAY) return
        val requestedUrl = engine.activeUrl.orEmpty()
        // An overview URL may lack its trailing slash, which the ISBN lookup needs.
        fun identity(url: String) = ReaderSessionController.bookIdentity(
            url.substringBefore("#").substringBefore("?").trimEnd('/') + "/"
        )
        fun isRequestedBook(url: String) = requestedUrl.isBlank() || identity(url) == identity(requestedUrl)
        if (!isRequestedBook(pageUrl)) return
        if (startUrl.isNotBlank() && !ReaderSessionController.isBookOverviewUrl(startUrl)) {
            if (isRequestedBook(startUrl)) navigator.openUrl(startUrl)
            return
        }
        cancelRequestTimeout()
        engine.clearRequest()
        skipNextRestoreScroll = false
        setChapterNavLoading(false)
        binding.progressBar.visibility = View.GONE
        showBookLoadFailed()
        Toast.makeText(activity, "Couldn't find starting chapter for this book.", Toast.LENGTH_SHORT).show()
    }

    /**
     * A background (append/prepend/preload) load landed somewhere other than a chapter.
     * @param sessionLost the engine was redirected to a login page; pause preloading.
     */
    fun abortBackgroundLoad(sessionLost: Boolean) {
        val purpose = engine.activePurpose
        cancelRequestTimeout()
        engine.clearRequest()
        when {
            purpose == HiddenLoadPurpose.APPEND -> isAppendingChapter = false
            purpose == HiddenLoadPurpose.PREPEND -> isPrependingChapter = false
            purpose == HiddenLoadPurpose.PRELOAD && sessionLost -> preloadQueue.clear()
        }
    }

    /** Clears active loading state after a main-frame WebView error so requests never hang. */
    fun onMainFrameLoadError() {
        val purpose = engine.activePurpose
        if (purpose == HiddenLoadPurpose.IDLE) return
        cancelRequestTimeout()
        engine.clearRequest()
        when (purpose) {
            HiddenLoadPurpose.APPEND -> isAppendingChapter = false
            HiddenLoadPurpose.PREPEND -> isPrependingChapter = false
            HiddenLoadPurpose.PRELOAD -> pumpPreloadQueue()
            HiddenLoadPurpose.DISPLAY -> {
                skipNextRestoreScroll = false
                setChapterNavLoading(false)
                binding.progressBar.visibility = View.GONE
                showBookLoadFailed()
            }
            HiddenLoadPurpose.IDLE -> Unit
        }
    }

    /** Removes the current chapter from cache and performs a fresh full-document load. */
    fun reloadCurrentChapter() {
        // After a failed book open, retry that book rather than the one before it.
        val url = placeholderUrl ?: state.currentUrl
        if (url.isBlank()) return
        val key = normalizeCacheKey(url)
        chapterCache.remove(key)
        preloadQueue.clear()
        navigateOnlyUrl = key
        openChapter(key, fragment = null)
    }

    /** Debug only: one complete style capture per book is enough. */
    fun needsStyleCapture(url: String): Boolean {
        val style = bookStyles[ReaderSessionController.bookIdentity(url)]
        return style == null || !style.contentFound || style.timedOut
    }

    /** Stores captured publisher CSS for the debug "View original layout" prototype. */
    fun onPageStylesCaptured(rawJson: String) {
        runCatching {
            val style = CapturedPageStyle.parse(rawJson)
            if (style.url.isBlank() ||
                !UrlUtils.isOreillyHost(UrlUtils.hostOf(style.url)) ||
                !style.url.contains("/library/view/", ignoreCase = true)
            ) {
                return
            }
            val chKey = ReaderSessionController.canonicalChapterKey(style.url)
            val bookId = ReaderSessionController.bookIdentity(style.url)
            if (bookId.isBlank() || chKey.isBlank()) return

            val existingCh = chapterStyles[chKey]
            val isBetterForCh = existingCh == null ||
                (style.contentFound && !existingCh.contentFound) ||
                (style.contentFound == existingCh.contentFound && style.sheets.isNotEmpty())
            if (isBetterForCh) {
                chapterStyles[chKey] = style
            }

            val existingBook = bookStyles[bookId]
            val isBetterForBook = existingBook == null ||
                (style.contentFound && !existingBook.contentFound) ||
                (style.contentFound == existingBook.contentFound &&
                    ((existingBook.timedOut && !style.timedOut) ||
                        (existingBook.timedOut == style.timedOut && style.sheets.size >= existingBook.sheets.size)))
            if (isBetterForBook) {
                bookStyles[bookId] = style
            }

            Log.d(
                HiddenEngine.TAG,
                "pageStylesCaptured ch=$chKey found=${style.contentFound} timedOut=${style.timedOut} readable=${style.readableCount} blocked=${style.blockedCount} chars=${style.cssBytes} waitMs=${style.waitMs}"
            )
        }.onFailure { Log.w(HiddenEngine.TAG, "Failed to parse captured page styles", it) }
    }

    /** Opens the current cached chapter in the debug-only static WebView modal. */
    fun showOriginalLayoutDebug() {
        val key = normalizeCacheKey(state.currentUrl)
        val cached = chapterCache[key]
        if (cached == null) {
            Toast.makeText(activity, "Current chapter is not cached yet", Toast.LENGTH_SHORT).show()
            return
        }
        val chKey = ReaderSessionController.canonicalChapterKey(cached.url)
        val bookId = ReaderSessionController.bookIdentity(cached.url)
        val style = chapterStyles[chKey] ?: bookStyles[bookId]
        OriginalLayoutDialog.show(activity, cached, style)
    }

    // endregion

    // region Nav bar & progress

    private fun beginEngineLoad(purpose: HiddenLoadPurpose, url: String) {
        cancelRequestTimeout()
        cancelFetchFallback()
        // A navigation would kill a verification fetch; it is retried later.
        endVerification()
        if (tocGate.isPending && tocFetchSent) scheduleTocFetch(TOC_BUSY_RECHECK_MS)
        engine.begin(purpose, url)
        engine.activeToken?.let { scheduleRequestTimeout(it, purpose) }
    }

    private fun scheduleRequestTimeout(token: Long, purpose: HiddenLoadPurpose) {
        cancelRequestTimeout()
        val timeoutMs = if (purpose == HiddenLoadPurpose.DISPLAY) {
            DISPLAY_REQUEST_TIMEOUT_MS
        } else {
            BACKGROUND_REQUEST_TIMEOUT_MS
        }
        val runnable = Runnable {
            val currentPurpose = engine.activePurpose
            if (!engine.cancelIfTokenMatches(token)) return@Runnable
            Log.w(HiddenEngine.TAG, "Hidden engine request timed out (token=$token, purpose=$currentPurpose)")
            when (currentPurpose) {
                HiddenLoadPurpose.APPEND -> isAppendingChapter = false
                HiddenLoadPurpose.PREPEND -> isPrependingChapter = false
                HiddenLoadPurpose.PRELOAD -> pumpPreloadQueue()
                HiddenLoadPurpose.DISPLAY -> {
                    skipNextRestoreScroll = false
                    setChapterNavLoading(false)
                    binding.progressBar.visibility = View.GONE
                    showBookLoadFailed()
                    Toast.makeText(activity, "Timed out loading chapter. Tap again to retry.", Toast.LENGTH_SHORT).show()
                }
                HiddenLoadPurpose.IDLE -> Unit
            }
        }
        requestTimeoutRunnable = runnable
        handler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelRequestTimeout() {
        requestTimeoutRunnable?.let { handler.removeCallbacks(it) }
        requestTimeoutRunnable = null
    }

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

    private fun deriveNavState(url: String = state.currentUrl): ReaderNavState = ReaderUiStateDeriver.deriveNavState(
        currentUrl = url,
        chapterToc = chapterToc,
        domPrevUrl = prevChapterUrl,
        domNextUrl = nextChapterUrl,
        activeOrigin = prefs.lastOreillyOrigin,
        isLoading = isChapterNavLoading,
        chromeVisible = chrome.readerChromeVisible,
        isFullscreen = chrome.isFullscreen,
        inReaderMode = isReading,
        hasOfficialToc = hasOfficialTocFor(state.currentUrl)
    )

    fun updateChapterNavVisibility(url: String) {
        val nav = deriveNavState()
        // Within a multi-chapter file there may be a heading to jump to even with no other file.
        val hasHeadings = !isChapterNavLoading &&
            ReaderSessionController.findInFileChapterAnchors(state.currentUrl, chapterToc).isNotEmpty()
        val canPrev = nav.canPrev || hasHeadings
        val canNext = nav.canNext || hasHeadings
        binding.btnPrevChapter.isEnabled = canPrev
        binding.btnPrevChapter.alpha = if (canPrev) 1f else 0.4f
        binding.btnNextChapter.isEnabled = canNext
        binding.btnNextChapter.alpha = if (canNext) 1f else 0.4f
        updateBookProgressBar(url, state.currentScrollPercent)
    }

    private fun updateBookProgressBar(chapterUrl: String, chapterPercent: Int) {
        if (!isReading || chrome.isFullscreen) {
            binding.bookProgressBar.visibility = View.GONE
            return
        }
        // While the bars are hidden, the chrome controller is fading this one out with them.
        if (!chrome.readerChromeVisible) return
        if (isChapterNavLoading && bookProgressChapters.isNotEmpty()) return
        // Hidden until the book's contents are known, rather than showing the chapter's figure.
        val overallPct = bookPercent(chapterUrl, chapterPercent)
        binding.bookProgressBar.visibility = if (overallPct != null) View.VISIBLE else View.GONE
        if (overallPct != null) binding.bookProgressBar.setProgressCompat(overallPct, true)
    }

    private fun bookPercent(chapterUrl: String, chapterPercent: Int): Int? =
        ReaderSessionController.computeOverallBookProgress(
            chapterUrl = chapterUrl,
            chapterPercent = chapterPercent,
            bookTocBookKey = bookTocBookKey,
            bookChapters = bookProgressChapters
        )

    // endregion

    // region Helpers

    private fun hasOfficialTocFor(url: String): Boolean =
        bookProgressChapters.isNotEmpty() &&
            bookTocBookKey.isNotBlank() &&
            ReaderSessionController.bookIdentity(url) == ReaderSessionController.bookIdentity(bookTocBookKey)

    /** Prev/next for [chapterUrl] using the shared TOC-first resolver. */
    private fun resolveAdjacent(chapterUrl: String, prevUrl: String, nextUrl: String): Pair<String, String> {
        val hasOfficialToc = hasOfficialTocFor(chapterUrl)
        val activeOrigin = prefs.lastOreillyOrigin
        val prev = ReaderSessionController.resolveAdjacentChapterUrl(
            currentUrl = chapterUrl,
            delta = -1,
            toc = chapterToc,
            domCandidate = prevUrl,
            hasOfficialToc = hasOfficialToc,
            activeOrigin = activeOrigin
        )
        val next = ReaderSessionController.resolveAdjacentChapterUrl(
            currentUrl = chapterUrl,
            delta = +1,
            toc = chapterToc,
            domCandidate = nextUrl,
            hasOfficialToc = hasOfficialToc,
            activeOrigin = activeOrigin
        )
        return prev to next
    }

    /** [percent] is through the file, which for a multi-chapter file is not the chapter. */
    private fun progressSubtitle(percent: Int): String {
        // Nothing, rather than the file's figure, until a multi-chapter file is laid out.
        val headings = headingBlocks()
        val shown = if (headings != null) sectionPercent(headings) ?: 0 else percent
        return if (shown > 0) "Chapter $shown% read" else "Reader"
    }

    private fun normalizeCacheKey(url: String): String = ReaderSessionController.normalizeCacheKey(url)

    private fun extractBookKey(url: String): String = ReaderSessionController.extractBookKey(url)

    // endregion

    companion object {
        private const val HEADING_OFFSET_DP = 24f
        private const val CHAPTER_NAV_TIMEOUT_MS = 30_000L
        private const val DISPLAY_REQUEST_TIMEOUT_MS = 30_000L
        private const val BACKGROUND_REQUEST_TIMEOUT_MS = 15_000L
        private const val PROGRESS_SAVE_DELAY_MS = 700L
        private const val OFFSCREEN_VIEW_CACHE = 7
        private const val TOC_FALLBACK_DELAY_MS = 350L
        private const val TOC_BUSY_RECHECK_MS = 300L
        private const val TOC_RETRY_DELAY_MS = 1_500L
        private const val TOC_REQUEST_TIMEOUT_MS = 8_000L
        private const val FAST_FETCH_TIMEOUT_MS = 4_000L
        private const val VERIFY_RETRY_DELAY_MS = 2_000L
        private const val MAX_CACHED_STYLE_CHAPTERS = 8
        private const val MAX_CACHED_STYLE_BOOKS = 4
    }
}
