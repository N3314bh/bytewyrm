package app.libraryproxyreader

import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.auth.AuthController
import app.libraryproxyreader.auth.SessionConfirmer
import app.libraryproxyreader.auth.SessionMonitor
import app.libraryproxyreader.data.BookDetailsRepository
import app.libraryproxyreader.data.BookTitleResolver
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.data.SecureCredentials
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.reader.BookDetails
import app.libraryproxyreader.reader.BookPreview
import app.libraryproxyreader.reader.ChapterCache
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.ui.BookCoverLoader
import app.libraryproxyreader.ui.BookDetailsController
import app.libraryproxyreader.ui.LibraryHomeController
import app.libraryproxyreader.ui.ReaderChromeController
import app.libraryproxyreader.ui.ReaderController
import app.libraryproxyreader.ui.ReaderImageLoader
import app.libraryproxyreader.ui.ReaderSettingsSheet
import app.libraryproxyreader.ui.SearchController
import app.libraryproxyreader.ui.isNightUi
import app.libraryproxyreader.util.DeepLinks
import app.libraryproxyreader.util.Perf
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderScriptInjector

/**
 * Hosts the app's single screen and wires its controllers together:
 *
 * - [HiddenEngine]: the hidden WebView that holds the library session and fetches content
 * - [EngineEventRouter]: routes the engine's page/bridge events to the controllers below
 * - [AuthController]: library sign-in gate, prompts and auto-login
 * - [ReaderController]: native chapter reader
 * - [SearchController] / [LibraryHomeController]: native search and home screens
 * - [BookDetailsController]: the book page between choosing a book and reading it
 * - [ReaderChromeController]: insets, fullscreen and auto-hiding bars
 *
 * The activity itself owns lifecycle, mode switching ([setUiMode]), the central URL router
 * ([openUrl]), and the toolbar / bottom-nav / overflow actions.
 */
class MainActivity : AppCompatActivity(), AppNavigator {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ReaderPreferences
    private lateinit var db: ReaderDatabase

    private val state = AppState()
    private lateinit var engine: HiddenEngine
    private lateinit var chrome: ReaderChromeController
    private lateinit var auth: AuthController
    private lateinit var sessionMonitor: SessionMonitor
    private lateinit var reader: ReaderController
    private lateinit var search: SearchController
    private lateinit var home: LibraryHomeController
    private lateinit var bookDetails: BookDetailsController
    private val bookDetailsRepository = BookDetailsRepository()
    private lateinit var engineRouter: EngineEventRouter

    private var bookmarkMenuItem: MenuItem? = null
    /** Where Back leads from the book page. */
    private var detailsReturnMode = UiMode.HOME

    /** Bookmarks/History/Settings return here, optionally with a URL to open. */
    private val openUrlLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val url = result.data?.getStringExtra(EXTRA_OPEN_URL)
        if (!url.isNullOrBlank()) {
            if (result.data?.getBooleanExtra(EXTRA_SHOW_BOOK_PAGE, false) == true) openBook(url) else openUrl(url)
        }
        applyKeepScreenOn()
        applyReaderStyles()
        auth.onReturnedToMainScreen()
    }

    // region Lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        prefs = ReaderPreferences(this)
        db = ReaderDatabase(this)
        createControllers(SecureCredentials(this))

        chrome.updateSystemBarAppearance(isNightUi(prefs))
        chrome.setup()
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        Perf.enabled = isDebuggable
        engine.configure(enableDebugging = isDebuggable, blockNetworkImage = state.uiMode != UiMode.AUTH)
        engineRouter.attach()
        reader.setup()
        search.setup()
        home.setup()
        bookDetails.setup()
        setupBottomNav()
        binding.btnBannerRelogin.setOnClickListener { auth.reauthViaLibraryPortal() }
        setupBackNavigation()
        applyKeepScreenOn()

        routeOnLaunch()
    }

    private fun createControllers(creds: SecureCredentials) {
        engine = HiddenEngine(binding.webView, ReaderSessionController())
        chrome = ReaderChromeController(
            activity = this,
            binding = binding,
            state = state,
            isChapterNavLoading = { reader.isChapterNavLoading },
            onBarsRestored = { reader.updateChapterNavVisibility(state.currentUrl) }
        )
        auth = AuthController(
            activity = this,
            binding = binding,
            prefs = prefs,
            creds = creds,
            state = state,
            engine = engine,
            navigator = this,
            bookPageUrl = { bookDetails.bookUrl },
            onStartingLogin = {
                reader.clearPreloadQueue()
                reader.setChapterNavLoading(false)
                sessionMonitor.abandonCheck()
                search.requeue()
            },
            onConsumePendingSearch = { run ->
                val req = search.pendingRequest
                search.pendingRequest = null
                if (run && req != null) {
                    search.runOnEngine(req)
                    true
                } else {
                    if (req != null) search.cancel()
                    false
                }
            }
        )
        sessionMonitor = SessionMonitor(prefs, auth, SessionConfirmer(this)) { binding.webView.settings.userAgentString }
        reader = ReaderController(
            this, binding, prefs, db, state, engine, chrome, navigator = this,
            isEngineReserved = { auth.isSilentLogin }
        )
        search = SearchController(
            this, binding, prefs, engine, auth, navigator = this,
            onSearchFailed = { sessionMonitor.checkNow() }
        )
        home = LibraryHomeController(
            this, binding, prefs, db, state, BookTitleResolver(db), auth, search, navigator = this
        )
        bookDetails = BookDetailsController(
            this, binding.bookDetails, prefs, db, bookDetailsRepository, navigator = this,
            userAgent = { binding.webView.settings.userAgentString },
            requireSignIn = { auth.requireAuthenticated() },
            isSignedIn = { auth.isAuthenticated },
            onLoadFailed = { sessionMonitor.checkNow() }
        )
        engineRouter = EngineEventRouter(
            this, binding, prefs, db, state, engine, auth, reader, search, navigator = this
        )
    }

    private fun routeOnLaunch() {
        when {
            !prefs.hasConfiguredPortal -> {
                auth.isAuthenticated = false
                prefs.isSessionVerified = false
                showLibraryHome()
                auth.showFirstRunPortalDialog()
            }
            prefs.isSessionVerified && prefs.lastOreillyOrigin.isNotBlank() -> {
                // Preserve a verified login across restarts (cookies persist in the WebView). If the
                // session actually expired server-side, the first redirect/401 flips it back and prompts.
                auth.isAuthenticated = true
                if (!handleIncomingIntent(intent)) {
                    showLibraryHome()
                }
            }
            else -> {
                DeepLinks.extractTargetUrl(intent, prefs.lastOreillyOrigin)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { if (isUnsupportedMedia(it)) showBooksOnly() else auth.pendingDeepLinkUrl = it }
                auth.isAuthenticated = false
                showLibraryHome()
                auth.showAuthRequiredPrompt()
            }
        }
    }

    private fun isUnsupportedMedia(url: String): Boolean {
        val uri = Uri.parse(url)
        val path = uri.path.orEmpty()
        return UrlUtils.isOreillyHost(uri.host?.lowercase().orEmpty()) &&
            (path.startsWith("/videos/", ignoreCase = true) || path.startsWith("/course/", ignoreCase = true))
    }

    private fun showBooksOnly() = Toast.makeText(this, R.string.books_only, Toast.LENGTH_SHORT).show()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    /** Opens an O'Reilly deep link (deferring it until sign-in if needed). Returns false if [intent] isn't one. */
    private fun handleIncomingIntent(intent: Intent?): Boolean {
        val targetUrl = DeepLinks.extractTargetUrl(intent, prefs.lastOreillyOrigin) ?: return false
        if (isUnsupportedMedia(targetUrl)) {
            showBooksOnly()
            return false
        }
        if (!auth.isAuthenticated) {
            auth.pendingDeepLinkUrl = targetUrl
            if (state.uiMode != UiMode.AUTH) {
                auth.showAuthRequiredPrompt()
            }
            return true
        }
        openUrl(targetUrl)
        return true
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOn()
        updateBookmarkIcon()
        if (state.uiMode == UiMode.HOME) {
            home.refresh()
        } else if (state.uiMode == UiMode.DETAILS) {
            bookDetails.refresh()
        }
        if (prefs.hasConfiguredPortal && !auth.isAuthenticated && !auth.isLoginInProgress) {
            auth.showAuthRequiredPrompt()
        }
        sessionMonitor.start()
    }

    override fun onPause() {
        super.onPause()
        sessionMonitor.stop()
        CookieManager.getInstance().flush()
        // Not state.currentScrollPercent: it is reset to 0 while the next chapter is loading.
        reader.flushProgress()
        if (state.currentUrl.isNotBlank()) {
            prefs.lastUrl = state.currentUrl
        }
    }

    override fun onDestroy() {
        chrome.release()
        reader.release()
        auth.release()
        bookDetailsRepository.release()
        CookieManager.getInstance().flush()
        binding.webView.destroy()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            ReaderImageLoader.trimMemory()
            BookCoverLoader.trimMemory()
            reader.chapterCache.trimTo(ChapterCache.DEFAULT_MAX_BYTES / 4)
        }
        // TRIM_MEMORY_UI_HIDDEN only means the app left the screen; keep chapters for the return.
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            reader.chapterCache.clear()
        }
    }

    // endregion

    // region Mode switching

    override fun setUiMode(mode: UiMode) {
        val previousMode = state.uiMode
        state.uiMode = mode
        engine.setBlockNetworkImage(mode != UiMode.AUTH && !auth.isSilentLogin)
        binding.libraryHomeContainer.visibility = visibleIf(mode == UiMode.HOME)
        binding.searchResultsContainer.visibility = visibleIf(mode == UiMode.SEARCH)
        binding.readerRecyclerView.visibility = visibleIf(mode == UiMode.READER)
        binding.bookDetails.root.visibility = visibleIf(mode == UiMode.DETAILS)
        binding.swipeRefresh.visibility = if (mode == UiMode.AUTH) {
            // Show the engine only for library login pages, never O'Reilly's own UI.
            val engineUrl = engine.pageUrl
            if (engineUrl.isBlank() || UrlUtils.isOreillyHost(UrlUtils.hostOf(engineUrl))) View.INVISIBLE else View.VISIBLE
        } else if (auth.isSilentLogin) {
            View.INVISIBLE
        } else {
            View.GONE
        }
        if (mode != UiMode.AUTH) {
            binding.sessionBanner.visibility = View.GONE
        }

        val inBook = mode == UiMode.READER
        binding.bottomNav.menu.findItem(R.id.nav_toc)?.isVisible = inBook
        binding.bottomNav.menu.findItem(R.id.nav_reader)?.isVisible = inBook
        binding.bottomNav.menu.findItem(R.id.nav_search)?.isVisible = !inBook
        binding.btnPrevChapter.visibility = visibleIf(inBook)
        binding.btnNextChapter.visibility = visibleIf(inBook)
        if (!inBook) {
            reader.onLeaveReader()
            chrome.resetForNonReaderMode()
        }

        when (mode) {
            UiMode.HOME -> {
                binding.bookProgressBar.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
                binding.toolbar.title = getString(R.string.app_name)
                binding.toolbar.subtitle = "My Library"
                binding.bottomNav.menu.findItem(R.id.nav_home)?.isChecked = true
                home.refresh()
            }
            UiMode.SEARCH -> {
                binding.bookProgressBar.visibility = View.GONE
                binding.toolbar.title = "Search books"
                binding.toolbar.subtitle = null
                binding.bottomNav.menu.findItem(R.id.nav_search)?.isChecked = true
            }
            UiMode.DETAILS -> {
                binding.bookProgressBar.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
                binding.toolbar.title = getString(R.string.title_book_details)
                binding.toolbar.subtitle = null
            }
            UiMode.AUTH -> {
                binding.bookProgressBar.visibility = View.GONE
            }
            UiMode.READER -> {
                if (previousMode != UiMode.READER) {
                    // Don't leave the other screen's title up while the chapter loads.
                    binding.toolbar.title = state.currentTitle
                    binding.toolbar.subtitle = null
                }
                chrome.setReaderChromeVisible(true, scheduleAutoHide = true)
                reader.refreshNavState()
            }
        }
        auth.onUiModeChanged()
        invalidateOptionsMenu()
        chrome.updateContentContainerMargins()
    }

    override fun showLibraryHome() = setUiMode(UiMode.HOME)

    /** Shows the engine WebView itself (library portal / SSO pages). */
    private fun showWebView() {
        auth.cancelSilentLogin()
        setUiMode(UiMode.AUTH)
        if (state.currentTitle.isNotBlank()) {
            binding.toolbar.title = state.currentTitle
        }
        binding.toolbar.subtitle =
            if (state.currentScrollPercent > 0) "${state.currentScrollPercent}% read" else null
        reader.updateChapterNavVisibility(state.currentUrl)
    }

    private fun visibleIf(visible: Boolean): Int = if (visible) View.VISIBLE else View.GONE

    // endregion

    // region Navigation

    /**
     * Central URL router. O'Reilly book overviews open the native book page and chapters the
     * native reader (both rewritten onto the active library origin); other O'Reilly pages are
     * never shown; library portal / SSO pages open in the engine WebView. Nothing but the portal
     * is reachable without a signed-in session.
     */
    override fun openUrl(url: String) = route(url, showBookPage = true)

    override fun readUrl(url: String) = route(url, showBookPage = false)

    override fun openBook(url: String, preview: BookPreview) {
        val overview = BookDetails.overviewUrl(UrlUtils.normalizeUrl(url))
        if (overview.isBlank() || !UrlUtils.isOreillyHost(UrlUtils.hostOf(overview))) {
            openUrl(url)
            return
        }
        val target = ReaderSessionController.rewriteToActiveOrigin(overview, prefs.lastOreillyOrigin)
        if (!auth.isAuthenticated) {
            auth.openAfterSignIn(target, read = false)
            auth.showAuthRequiredPrompt()
            return
        }
        // A search still waiting for a reply must not pull the user back off the book page.
        search.cancel()
        reader.flushProgress()
        when (state.uiMode) {
            UiMode.HOME, UiMode.SEARCH -> detailsReturnMode = state.uiMode
            // A reader still loading would come back blank: keep the earlier screen instead.
            UiMode.READER -> if (reader.hasContent) detailsReturnMode = UiMode.READER
            // Already on the book page, or back from signing in: Back leads where it did.
            UiMode.DETAILS, UiMode.AUTH -> Unit
        }
        setUiMode(UiMode.DETAILS)
        bookDetails.show(target, preview)
    }

    private fun leaveBookPage() {
        when {
            detailsReturnMode == UiMode.SEARCH && auth.isAuthenticated -> search.openScreen()
            detailsReturnMode == UiMode.READER && auth.isAuthenticated && reader.hasContent -> {
                setUiMode(UiMode.READER)
                reader.showProgressSubtitle()
            }
            else -> showLibraryHome()
        }
    }

    private fun route(url: String, showBookPage: Boolean) {
        val rawNormalized = UrlUtils.normalizeUrl(url)
        val isChapter = UrlUtils.isOreillyHost(UrlUtils.hostOf(rawNormalized)) &&
            rawNormalized.contains("/library/view/", ignoreCase = true) &&
            !rawNormalized.contains("temporary-access", ignoreCase = true)
        // Resolve book URLs onto the active library origin so History, Continue Reading and
        // Bookmarks keep working after switching libraries.
        val normalized = if (isChapter && prefs.lastOreillyOrigin.isNotBlank()) {
            ReaderSessionController.rewriteToActiveOrigin(rawNormalized, prefs.lastOreillyOrigin)
        } else {
            rawNormalized
        }
        val uri = Uri.parse(normalized)
        val host = uri.host?.lowercase().orEmpty()
        val fragment = uri.fragment?.takeIf { it.isNotBlank() }

        if (!auth.isPortalLoginTarget(normalized) && !auth.isAuthenticated) {
            if (isChapter) {
                val isBookPage = showBookPage && ReaderSessionController.isBookOverviewUrl(normalized)
                auth.openAfterSignIn(normalized, read = !isBookPage)
            }
            auth.showAuthRequiredPrompt()
            return
        }

        if (isUnsupportedMedia(normalized)) {
            showBooksOnly()
            // HOME is also the mode before any screen has been shown (cold start from a link).
            if (state.uiMode == UiMode.HOME || state.uiMode == UiMode.AUTH) showLibraryHome()
            return
        }

        if (isChapter) {
            if (showBookPage && ReaderSessionController.isBookOverviewUrl(normalized)) {
                openBook(normalized)
                return
            }
            search.cancel()
            reader.openChapter(normalized, fragment)
            return
        }

        if (UrlUtils.isOreillyHost(host)) {
            // Never display O'Reilly's web interface inside the app.
            if (normalized.contains("/login", ignoreCase = true) && prefs.hasConfiguredPortal) {
                auth.beginLibraryLogin(autoSubmit = false)
            } else {
                showLibraryHome()
            }
            return
        }

        // Library portal / SSO page: show it in the engine WebView.
        reader.prepareForNavigation(fragment)
        engine.clearRequest()
        reader.clearPreloadQueue()
        reader.setChapterNavLoading(false)
        sessionMonitor.abandonCheck()
        showWebView()
        auth.showLoginProgress()
        engine.loadUrl(normalized)
    }

    override fun openExternalUrl(url: String) {
        val uri = Uri.parse(url)
        runCatching {
            CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, uri)
        }.onFailure {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }.onFailure {
                openUrl(url)
            }
        }
    }

    private fun openCurrentInExternalBrowser() {
        val url = if (state.uiMode == UiMode.DETAILS) bookDetails.bookUrl else state.currentUrl
        if (url.isBlank()) return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    override fun openSettings() {
        openUrlLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    override fun openBookmarks() {
        openUrlLauncher.launch(Intent(this, BookmarksActivity::class.java))
    }

    override fun openHistory() {
        openUrlLauncher.launch(Intent(this, HistoryActivity::class.java))
    }

    override fun refreshLibraryHomeIfShowing() {
        if (isFinishing || isDestroyed) return
        if (state.uiMode == UiMode.HOME) {
            home.refresh()
        } else if (state.uiMode == UiMode.DETAILS) {
            // Called after a silent sign-in, so a book page that failed can load now.
            bookDetails.retryIfFailed()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    chrome.isFullscreen -> chrome.setFullscreen(false)
                    state.uiMode == UiMode.AUTH && binding.webView.canGoBack() -> binding.webView.goBack()
                    state.uiMode == UiMode.AUTH && !auth.isAuthenticated -> {
                        showLibraryHome()
                        auth.showAuthRequiredPrompt()
                    }
                    state.uiMode == UiMode.DETAILS -> leaveBookPage()
                    state.uiMode != UiMode.HOME -> {
                        if (state.uiMode == UiMode.SEARCH) search.cancel()
                        showLibraryHome()
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // endregion

    // region Styles

    override fun applyReaderStyles() {
        reader.applyStyle()
        if (state.uiMode != UiMode.AUTH) {
            engine.evaluate(ReaderScriptInjector.buildApplyStyleScript(prefs, isNightUi(prefs)))
        }
    }

    private fun applyKeepScreenOn() {
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // endregion

    // region Toolbar, bottom nav & overflow

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        bookmarkMenuItem = menu.findItem(R.id.action_bookmark)
        updateBookmarkIcon()
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        // Both act on the page being read, which the book page isn't.
        val onPage = state.uiMode != UiMode.DETAILS
        menu.findItem(R.id.action_bookmark)?.isVisible = onPage
        menu.findItem(R.id.action_fullscreen)?.isVisible = onPage
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_bookmark -> {
            toggleBookmark()
            true
        }
        R.id.action_fullscreen -> {
            chrome.setFullscreen(!chrome.isFullscreen)
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> {
                    search.cancel()
                    showLibraryHome()
                    if (!auth.isAuthenticated && prefs.hasConfiguredPortal) {
                        auth.showAuthRequiredPrompt()
                    }
                    true
                }
                R.id.nav_toc -> auth.requireAuthenticated().also { if (it) reader.showTocSheet() }
                R.id.nav_search -> auth.requireAuthenticated().also { if (it) search.openScreen() }
                R.id.nav_reader -> auth.requireAuthenticated().also { if (it) showReaderSettingsSheet() }
                R.id.nav_more -> {
                    showMoreDialog()
                    true
                }
                else -> false
            }
        }
    }

    private fun showReaderSettingsSheet() {
        ReaderSettingsSheet.show(
            activity = this,
            prefs = prefs,
            onStyleChanged = ::applyReaderStyles,
            onKeepScreenOnChanged = ::applyKeepScreenOn
        )
    }

    private fun showMoreDialog() {
        val optionsList = mutableListOf(
            getString(R.string.action_bookmarks),
            getString(R.string.action_history),
            getString(if (chrome.isFullscreen) R.string.action_exit_fullscreen else R.string.action_fullscreen),
            getString(R.string.action_reauth),
            getString(R.string.action_reload),
            getString(R.string.action_open_external),
            getString(R.string.action_settings)
        )
        val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val showOriginalDebug = isDebuggable && state.uiMode == UiMode.READER
        if (showOriginalDebug) {
            optionsList.add("View original layout (debug)")
        }
        val options = optionsList.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> if (auth.requireAuthenticated()) openBookmarks()
                    1 -> if (auth.requireAuthenticated()) openHistory()
                    2 -> if (auth.requireAuthenticated()) chrome.setFullscreen(!chrome.isFullscreen)
                    3 -> auth.reauthViaLibraryPortal()
                    4 -> if (state.uiMode == UiMode.DETAILS) {
                        if (auth.requireAuthenticated()) bookDetails.reload()
                    } else if (state.uiMode == UiMode.READER) {
                        if (auth.requireAuthenticated()) reader.reloadCurrentChapter()
                    } else if (state.uiMode == UiMode.AUTH || auth.requireAuthenticated()) {
                        engine.reload()
                    }
                    5 -> if (auth.requireAuthenticated()) openCurrentInExternalBrowser()
                    6 -> openSettings()
                    7 -> if (showOriginalDebug) reader.showOriginalLayoutDebug()
                }
            }
            .show()
    }

    private fun toggleBookmark() {
        val url = state.currentUrl
        if (url.isBlank()) return
        if (db.isBookmarked(url)) {
            db.deleteBookmark(url)
            Toast.makeText(this, R.string.bookmark_removed, Toast.LENGTH_SHORT).show()
        } else {
            db.upsertBookmark(url, state.currentTitle.ifBlank { url }, state.currentScrollPercent)
            Toast.makeText(this, R.string.bookmark_saved, Toast.LENGTH_SHORT).show()
        }
        updateBookmarkIcon()
    }

    override fun updateBookmarkIcon() {
        val saved = state.currentUrl.isNotBlank() && db.isBookmarked(state.currentUrl)
        bookmarkMenuItem?.setIcon(if (saved) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
        bookmarkMenuItem?.title = getString(if (saved) R.string.action_remove_bookmark else R.string.action_bookmark)
    }

    // endregion

    companion object {
        const val EXTRA_OPEN_URL = "extra_open_url"
        /** With [EXTRA_OPEN_URL]: show the book's page instead of opening the URL. */
        const val EXTRA_SHOW_BOOK_PAGE = "extra_show_book_page"
    }
}
