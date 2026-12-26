package app.libraryproxyreader

import android.content.Intent
import android.graphics.Bitmap
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import app.libraryproxyreader.auth.AuthController
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.reader.HiddenLoadPurpose
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.ui.ReaderController
import app.libraryproxyreader.ui.SearchController
import app.libraryproxyreader.util.Perf
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.EnginePage
import app.libraryproxyreader.web.EngineRequestFilter
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderBridge
import app.libraryproxyreader.web.ReaderScriptInjector

/**
 * Wires the hidden engine WebView's callbacks (page lifecycle, progress, JS bridge) and routes
 * each event to the controller that owns it. This is the only place that knows how auth,
 * reader and search react to what the engine loads.
 */
class EngineEventRouter(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: ReaderPreferences,
    private val db: ReaderDatabase,
    private val state: AppState,
    private val engine: HiddenEngine,
    private val auth: AuthController,
    private val reader: ReaderController,
    private val search: SearchController,
    private val navigator: AppNavigator
) {
    /** True while the engine WebView is off screen (anything but AUTH mode). */
    private val isEngineHidden: Boolean get() = state.uiMode != UiMode.AUTH

    fun attach() {
        val webView = engine.webView
        webView.addJavascriptInterface(createBridge(), "ReaderBridge")
        webView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            binding.swipeRefresh.isEnabled = scrollY <= 0
        }
        binding.swipeRefresh.setOnRefreshListener { engine.reload() }
        webView.webChromeClient = EngineChromeClient()
        webView.webViewClient = EngineClient()
    }

    // region JS bridge

    private val isDebuggable: Boolean
        get() = (activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun createBridge() = ReaderBridge(
        onScrollProgressChanged = { url, percent -> onUi { onWebScrollProgress(url, percent) } },
        onSessionMaybeExpired = { onUi { auth.onSessionMaybeExpired() } },
        onActionFeedback = { message -> onUi { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() } },
        onAutoLoginStatus = { status -> onUi { auth.onAutoLoginStatus(status) } },
        onChapterExtracted = { json -> onUi { reader.onChapterExtracted(json) } },
        onChapterPrefetched = { json -> onUi { reader.onChapterPrefetched(json) } },
        onSearchResults = { json -> onUi { search.onResults(json) } },
        onBookTocFetched = { json -> onUi { reader.onBookTocFetched(json) } },
        onBookTocFailed = { bookKey -> onUi { reader.onBookTocFailed(bookKey) } },
        onBookStartUrl = { url, pageUrl -> onUi { reader.onBookStartUrlResolved(url, pageUrl) } },
        onBookTitleResolved = { bookKey, fullTitle ->
            onUi {
                if (bookKey.isNotBlank() && fullTitle.isNotBlank()) {
                    db.updateHistoryTitleByKey(bookKey, fullTitle)
                    val bookUrl = "https://learning.oreilly.com$bookKey"
                    db.updateSlugBookmarkTitles(
                        bookKey, ReaderSessionController.extractBookTitle("", bookUrl), fullTitle
                    )
                    navigator.refreshLibraryHomeIfShowing()
                }
            }
        },
        onChapterFetched = { json -> onUi { reader.onChapterFetched(json) } },
        onPageStylesCaptured = { json ->
            if (isDebuggable && json.length <= MAX_CAPTURED_STYLE_CHARS) {
                onUi { reader.onPageStylesCaptured(json) }
            }
        }
    )

    /** Scroll progress reported by the page itself; only meaningful while the WebView is visible. */
    private fun onWebScrollProgress(url: String, percent: Int) {
        if (isEngineHidden) return
        if (url == state.currentUrl || state.currentUrl.isBlank()) {
            state.currentScrollPercent = percent
        }
        if (percent > 0) {
            binding.toolbar.subtitle = "$percent% read"
            db.updateScrollProgress(url, percent)
        }
    }

    private fun onUi(block: () -> Unit) = activity.runOnUiThread(block)

    // endregion

    // region Chrome client

    private inner class EngineChromeClient : WebChromeClient() {
        // A hidden sign-in must not pop the portal's own dialogs over the native screen.
        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?) =
            dismissIfSilent(result) || super.onJsAlert(view, url, message, result)

        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?) =
            dismissIfSilent(result) || super.onJsConfirm(view, url, message, result)

        override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?
        ) = dismissIfSilent(result) || super.onJsPrompt(view, url, message, defaultValue, result)

        private fun dismissIfSilent(result: JsResult?): Boolean {
            if (!auth.isSilentLogin || result == null) return false
            result.cancel()
            return true
        }

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            // Sign-in has its own spinner; per-page progress would restart on every redirect.
            val showProgress = !auth.isLoginInProgress && engine.activePurpose == HiddenLoadPurpose.DISPLAY
            if (showProgress) {
                val loading = newProgress in 1..99 || reader.isChapterNavLoading
                binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
            }
            if (newProgress >= 100) {
                binding.swipeRefresh.isRefreshing = false
            }
        }

        override fun onReceivedTitle(view: WebView?, title: String?) {
            // Hidden preloads/fetches must never overwrite the visible reader's title or
            // record another chapter's title in history.
            if (isEngineHidden) return
            val safeTitle = title?.trim().orEmpty()
            if (safeTitle.isNotBlank() && !safeTitle.equals("Webpage not available", ignoreCase = true)) {
                state.currentTitle = safeTitle
                binding.toolbar.title = safeTitle
            }
        }
    }

    // endregion

    // region WebView client

    private inner class EngineClient : WebViewClient() {

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val uri = request?.url ?: return null
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path?.lowercase().orEmpty()
            if (EngineRequestFilter.shouldBlock(host, path, skipHeavyAssets = !auth.isLoginInProgress)) {
                return EngineRequestFilter.emptyResponse()
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            val scheme = uri.scheme?.lowercase().orEmpty()
            // Keep all http/https navigation inside the WebView so library proxy / SSO chains
            // (EZproxy, OpenAthens, Shibboleth, Gale, ProQuest) work seamlessly.
            if (scheme == "http" || scheme == "https") return false
            return runCatching {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
                true
            }.getOrDefault(true)
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame != true) return
            onUi {
                binding.progressBar.visibility = View.GONE
                binding.swipeRefresh.isRefreshing = false
                if (auth.isLoginInProgress && !auth.isSilentLogin) auth.onManualLoadError()
                if (auth.isSilentLogin) {
                    auth.onSilentLoadError()
                    return@onUi
                }
                reader.onMainFrameLoadError()
                val desc = error?.description?.toString().orEmpty()
                Toast.makeText(activity, "Network error loading page: $desc", Toast.LENGTH_LONG).show()
            }
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            binding.sessionBanner.visibility = View.GONE
            if (url.isNullOrBlank()) return
            val isOreilly = UrlUtils.isOreillyHost(UrlUtils.hostOf(url))
            if (isOreilly) {
                view?.evaluateJavascript(ReaderScriptInjector.buildPassiveTocObserverScript(), null)
            }
            if (auth.isLoginInProgress) {
                // Any navigation or reload during sign-in supersedes a running capability check.
                auth.cancelCapabilityCheck()
                auth.cancelStallFailure()
                auth.showLoginProgress()
            }
            if (!isEngineHidden) {
                // Never allow O'Reilly's web interface to flash on screen.
                binding.swipeRefresh.visibility = if (isOreilly) View.INVISIBLE else View.VISIBLE
                state.currentUrl = url
                prefs.lastUrl = url
                navigator.updateBookmarkIcon()
            }
        }

        override fun onPageCommitVisible(view: WebView?, url: String?) {
            super.onPageCommitVisible(view, url)
            if (url.isNullOrBlank()) return
            val page = EnginePage.classify(url)
            if (!page.isOreilly) {
                if (auth.isLoginInProgress) auth.onLibraryPageCommitted()
                return
            }
            if (!isEngineHidden) {
                binding.swipeRefresh.visibility = View.INVISIBLE
            }
            view?.evaluateJavascript(ReaderScriptInjector.buildPassiveTocObserverScript(), null)
            // Extract as early as possible; onPageFinished extracts again as a fallback.
            val looksLikeChapter = !auth.isSilentLogin &&
                url.contains("/library/view/", ignoreCase = true) &&
                !page.isTempAccess &&
                !ReaderSessionController.isBookOverviewUrl(url)
            if (looksLikeChapter) {
                view?.evaluateJavascript(ReaderScriptInjector.buildExtractChapterScript(), null)
                if (isDebuggable && reader.needsStyleCapture(url)) {
                    view?.evaluateJavascript(ReaderScriptInjector.buildCapturePageStylesScript(), null)
                }
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            binding.swipeRefresh.isRefreshing = false
            Perf.time("cookie flush (UI)") { CookieManager.getInstance().flush() }
            if (!url.isNullOrBlank()) {
                handlePageFinished(view, url)
            }
        }
    }

    // endregion

    // region Page-finished routing

    private fun handlePageFinished(view: WebView?, url: String) {
        val page = EnginePage.classify(url)
        val savedProgress = recordPageVisit(view, page)

        if (page.isLearningHost && !page.isLoginUrl && !page.isTempAccess &&
            url.contains("/library/view/", ignoreCase = true)
        ) {
            auth.saveActiveOreillyOrigin(page.uri)
        }

        if (!auth.isLoginInProgress) {
            if (page.isOreilly && !page.isChapter) {
                view?.evaluateJavascript(ReaderScriptInjector.buildSessionCheckScript(), null)
            }
            // While signing in, the user is already inside the login flow: don't run
            // session-expiry checks (which false-positive on login pages) or consume pending
            // search/resume targets before verifySessionCapability() unlocks the session.
            if (handlePendingSearch(page)) return
            if (handlePendingResume(page)) return
        } else {
            if (!isEngineHidden && page.isOreilly && !page.isLoginUrl) {
                navigator.applyReaderStyles()
            }
            auth.maybeRunAutoLogin(view, url)
        }

        if (routeByPageType(view, page)) return

        if (!isEngineHidden) {
            if (savedProgress > 2 && state.lastRestoredUrl != url) {
                state.lastRestoredUrl = url
                view?.evaluateJavascript(ReaderScriptInjector.buildRestoreScrollScript(savedProgress), null)
            }
            reader.updateChapterNavVisibility(url)
            navigator.updateBookmarkIcon()
        }
    }

    /**
     * Updates the current page/title when the WebView is visible; returns saved scroll %.
     * History is not recorded here: sign-in navigation (e.g. Back to an earlier page) must not
     * bring back a book the user deleted. The native reader records what is actually read.
     */
    private fun recordPageVisit(view: WebView?, page: EnginePage): Int {
        val url = page.url
        if (!isEngineHidden) {
            state.currentUrl = url
            val pageTitle = view?.title?.trim().orEmpty().ifBlank { url }
            state.currentTitle = pageTitle
            binding.toolbar.title = pageTitle
            prefs.lastUrl = url
        }
        return db.getScrollProgress(url)
    }

    /** Runs (or abandons) a search that was waiting for the engine to reach O'Reilly. */
    private fun handlePendingSearch(page: EnginePage): Boolean {
        val request = search.pendingRequest ?: return false
        return when {
            page.isUsableOreilly -> {
                search.pendingRequest = null
                search.runOnEngine(request)
                true
            }
            !page.isOreilly || page.isLoginUrl -> {
                // The search was redirected to a library login — require sign-in.
                search.onSignInRequired()
                auth.isAuthenticated = false
                binding.progressBar.visibility = View.GONE
                auth.showAuthRequiredPrompt()
                true
            }
            else -> false
        }
    }

    /** Reopens the chapter that was interrupted by a sign-in, once O'Reilly is reachable. */
    private fun handlePendingResume(page: EnginePage): Boolean {
        val resume = auth.pendingResumeUrl
        if (resume.isNullOrBlank() || !page.isUsableOreilly) return false
        auth.pendingResumeUrl = null
        if (page.url == resume) return false
        navigator.readUrl(resume)
        return true
    }

    /** Reacts to the kind of page that loaded. Returns true when nothing further should run. */
    private fun routeByPageType(view: WebView?, page: EnginePage): Boolean = when {
        auth.isLoginInProgress -> {
            // While signing in, always verify any usable O'Reilly page (including a chapter or
            // book overview landing page) before unlocking the app.
            when {
                page.isUsableOreilly -> {
                    auth.verifySessionCapability(view, page.url)
                    true
                }
                page.isOreilly && page.isLoginUrl && prefs.hasConfiguredPortal -> {
                    auth.bounceOreillyLoginToPortal()
                    true
                }
                page.isOreilly && page.isTempAccess -> {
                    auth.onAuthDeadEnd()
                    true
                }
                !page.isOreilly -> {
                    // Library login / SSO / CAPTCHA page — render it so the user can sign in.
                    auth.onLibraryPageShown(view)
                    false
                }
                else -> false
            }
        }
        page.isBookOverview -> {
            if (engine.activePurpose == HiddenLoadPurpose.DISPLAY) {
                view?.evaluateJavascript(ReaderScriptInjector.buildResolveBookStartChapterScript(), null)
            }
            false
        }
        page.isChapter -> {
            view?.evaluateJavascript(ReaderScriptInjector.buildExtractChapterScript(), null)
            if (isDebuggable && reader.needsStyleCapture(page.url)) {
                view?.evaluateJavascript(ReaderScriptInjector.buildCapturePageStylesScript(), null)
            }
            false
        }
        engine.activePurpose == HiddenLoadPurpose.DISPLAY -> handleDisplayLoadMissedChapter(page)
        else -> {
            // A background preload was redirected to login / a non-chapter page: bail out cleanly.
            reader.abortBackgroundLoad(sessionLost = !page.isOreilly || page.isLoginUrl)
            false
        }
    }

    /** The user asked to open a chapter, but the engine landed somewhere else. */
    private fun handleDisplayLoadMissedChapter(page: EnginePage): Boolean {
        val requestedChapter = engine.activeUrl
        engine.clearRequest()
        return when {
            !page.isOreilly -> {
                // Redirected to the library portal / EZproxy / SSO login — require sign-in.
                auth.invalidateSession(resumeUrl = requestedChapter)
                reader.setChapterNavLoading(false)
                binding.progressBar.visibility = View.GONE
                auth.showAuthRequiredPrompt()
                false
            }
            page.isLoginUrl && prefs.hasConfiguredPortal -> {
                // Redirected to O'Reilly's login page — require sign-in via the library portal.
                auth.invalidateSession(resumeUrl = requestedChapter)
                reader.setChapterNavLoading(false)
                binding.progressBar.visibility = View.GONE
                auth.showAuthRequiredPrompt()
                true
            }
            !page.isTempAccess -> {
                // Landed on O'Reilly home or another non-chapter page — go to the native Home.
                if (reader.isChapterNavLoading) {
                    reader.setChapterNavLoading(false)
                }
                binding.progressBar.visibility = View.GONE
                navigator.showLibraryHome()
                true
            }
            else -> false
        }
    }

    // endregion

    companion object {
        private const val MAX_CAPTURED_STYLE_CHARS = 2_000_000
    }
}
