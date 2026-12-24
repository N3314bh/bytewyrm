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
import app.libraryproxyreader.data.BookTitleResolver
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.data.SecureCredentials
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.reader.ChapterCache
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.ui.BookCoverLoader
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
    private lateinit var reader: ReaderController
    private lateinit var search: SearchController
    private lateinit var home: LibraryHomeController
    private lateinit var engineRouter: EngineEventRouter

    private var bookmarkMenuItem: MenuItem? = null

    /** Bookmarks/History/Settings return here, optionally with a URL to open. */
    private val openUrlLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val url = result.data?.getStringExtra(EXTRA_OPEN_URL)
        if (!url.isNullOrBlank()) {
            openUrl(url)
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
            onFullscreenExited = { reader.updateChapterNavVisibility(state.currentUrl) }
        )
        auth = AuthController(
            activity = this,
            binding = binding,
            prefs = prefs,
            creds = creds,
            state = state,
            engine = engine,
            navigator = this,
            onStartingLogin = {
                reader.clearPreloadQueue()
                reader.setChapterNavLoading(false)
            },
            onConsumePendingSearch = { run ->
                val req = search.pendingRequest
                search.pendingRequest = null
                if (run && req != null) {
                    search.runOnEngine(req)
                    true
                } else {
                    false
                }
            }
        )
        reader = ReaderController(
            this, binding, prefs, db, state, engine, chrome, navigator = this,
            isEngineReserved = { auth.isSilentLogin }
        )
        search = SearchController(this, binding, prefs, db, engine, auth, navigator = this)
        home = LibraryHomeController(
            this, binding, prefs, db, state, BookTitleResolver(db), auth, search, navigator = this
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
                    ?.let { auth.pendingDeepLinkUrl = it }
                auth.isAuthenticated = false
                showLibraryHome()
                auth.showAuthRequiredPrompt()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    /** Opens an O'Reilly deep link (deferring it until sign-in if needed). Returns false if [intent] isn't one. */
    private fun handleIncomingIntent(intent: Intent?): Boolean {
        val targetUrl = DeepLinks.extractTargetUrl(intent, prefs.lastOreillyOrigin) ?: return false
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
        }
        if (prefs.hasConfiguredPortal && !auth.isAuthenticated && !auth.isLoginInProgress) {
            auth.showAuthRequiredPrompt()
        }
    }

    override fun onPause() {
        super.onPause()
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
        state.uiMode = mode
        engine.setBlockNetworkImage(mode != UiMode.AUTH && !auth.isSilentLogin)
        binding.libraryHomeContainer.visibility = visibleIf(mode == UiMode.HOME)
        binding.searchResultsContainer.visibility = visibleIf(mode == UiMode.SEARCH)
        binding.readerRecyclerView.visibility = visibleIf(mode == UiMode.READER)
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
        if (!inBook) {
            reader.onLeaveReader()
            chrome.resetForNonReaderMode()
        }

        when (mode) {
            UiMode.HOME -> {
                binding.chapterNavBar.visibility = View.GONE
                binding.bookProgressBar.visibility = View.GONE
                binding.progressBar.visibility = View.GONE
                binding.toolbar.title = getString(R.string.app_name)
                binding.toolbar.subtitle = "My Library"
                binding.bottomNav.menu.findItem(R.id.nav_home)?.isChecked = true
                home.refresh()
            }
            UiMode.SEARCH -> {
                binding.chapterNavBar.visibility = View.GONE
                binding.bookProgressBar.visibility = View.GONE
                binding.toolbar.title = "Search"
                binding.toolbar.subtitle = null
                binding.bottomNav.menu.findItem(R.id.nav_search)?.isChecked = true
            }
            UiMode.AUTH -> {
                binding.bookProgressBar.visibility = View.GONE
            }
            UiMode.READER -> {
                chrome.setReaderChromeVisible(true, scheduleAutoHide = true)
                reader.refreshNavState()
            }
        }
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
     * Central URL router. O'Reilly chapters open in the native reader (rewritten onto the active
     * library origin); other O'Reilly pages are never shown; library portal / SSO pages open in
     * the engine WebView. Nothing but the portal is reachable without a signed-in session.
     */
    override fun openUrl(url: String) {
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
                auth.pendingResumeUrl = normalized
            }
            auth.showAuthRequiredPrompt()
            return
        }

        if (isChapter) {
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
        showWebView()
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
        if (state.currentUrl.isBlank()) return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(state.currentUrl)))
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
        if (state.uiMode == UiMode.HOME && !isFinishing && !isDestroyed) {
            home.refresh()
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
                    state.uiMode != UiMode.HOME -> showLibraryHome()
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
                    4 -> if (state.uiMode == UiMode.READER) {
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
    }
}
