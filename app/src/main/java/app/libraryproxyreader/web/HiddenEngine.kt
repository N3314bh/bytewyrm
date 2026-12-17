package app.libraryproxyreader.web

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import app.libraryproxyreader.reader.HiddenLoadPurpose
import app.libraryproxyreader.reader.ReaderSessionController

/**
 * The hidden "engine" WebView that holds the library/EZproxy session and fetches O'Reilly
 * pages for the native reader, plus the bookkeeping of what it is currently loading and why.
 */
class HiddenEngine(
    val webView: WebView,
    val session: ReaderSessionController
) {
    val activePurpose: HiddenLoadPurpose get() = session.activePurpose
    val activeUrl: String? get() = session.activeUrl
    val isBusy: Boolean get() = activePurpose != HiddenLoadPurpose.IDLE

    /** URL of the page currently loaded in the engine WebView (blank if none). */
    val pageUrl: String get() = webView.url.orEmpty()

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(enableDebugging: Boolean, blockNetworkImage: Boolean) {
        if (enableDebugging) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
        }
        setBlockNetworkImage(blockNetworkImage)
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
    }

    /**
     * Skip image downloads while the engine is hidden (the native reader loads images itself);
     * login/CAPTCHA pages need them, so AUTH mode turns them back on.
     */
    fun setBlockNetworkImage(block: Boolean) {
        webView.settings.blockNetworkImage = block
    }

    /** Starts tracking a new hidden load, aborting whatever the engine was doing. */
    fun begin(purpose: HiddenLoadPurpose, url: String) {
        stopIfBusy()
        session.beginHiddenLoad(purpose, url)
    }

    /** Aborts the in-flight hidden load (if any) and forgets it. */
    fun cancel() {
        stopIfBusy()
        session.clearActiveRequest()
    }

    /** Forgets the active request without stopping the WebView. */
    fun clearRequest() = session.clearActiveRequest()

    fun upgradeActivePreloadTo(purpose: HiddenLoadPurpose, url: String): Boolean =
        session.upgradeActivePreloadTo(purpose, url)

    fun loadUrl(url: String) = webView.loadUrl(url)

    fun evaluate(script: String, onResult: ((String?) -> Unit)? = null) {
        webView.evaluateJavascript(script, onResult?.let { cb -> android.webkit.ValueCallback<String> { cb(it) } })
    }

    fun postDelayed(delayMs: Long, action: () -> Unit) {
        webView.postDelayed(action, delayMs)
    }

    fun reload() = webView.reload()

    private fun stopIfBusy() {
        if (isBusy) webView.stopLoading()
    }

    /**
     * Prefers in-page SPA soft navigation (clicking the matching link inside the loaded
     * O'Reilly page) so React swaps only the chapter content without tearing down the page.
     * Falls back immediately to loadUrl() when switching books or no link matches, and after
     * a timeout if the SPA transition stalls.
     */
    fun navigate(targetUrl: String, purpose: HiddenLoadPurpose) {
        val targetKey = ReaderSessionController.normalizeCacheKey(targetUrl)
        val currentBook = ReaderSessionController.extractBookKey(pageUrl)
        val targetBook = ReaderSessionController.extractBookKey(targetKey)
        val canTrySpa = currentBook.isNotBlank() &&
            currentBook == targetBook &&
            targetBook.contains("/library/view/") &&
            !ReaderSessionController.isBookOverviewUrl(targetKey)
        if (!canTrySpa) {
            webView.loadUrl(targetUrl)
            return
        }
        evaluate(ReaderScriptInjector.buildSpaNavigateScript(targetKey)) { result ->
            if (!isStillLoading(purpose, targetKey)) return@evaluate
            val clicked = result?.contains("CLICKED") == true
            Log.d(TAG, "spaNav purpose=$purpose target=$targetKey result=$result")
            if (!clicked) {
                webView.loadUrl(targetUrl)
                return@evaluate
            }
            postDelayed(SPA_TIMEOUT_MS) {
                if (isStillLoading(purpose, targetKey)) {
                    Log.d(TAG, "spaNav timeout -> loadUrl target=$targetKey")
                    webView.loadUrl(targetUrl)
                }
            }
        }
    }

    private fun isStillLoading(purpose: HiddenLoadPurpose, targetKey: String): Boolean =
        activePurpose == purpose && activeUrl == targetKey

    companion object {
        const val TAG = "LibraryProxyReader"
        private const val SPA_TIMEOUT_MS = 900L
    }
}
