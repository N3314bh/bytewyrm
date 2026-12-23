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
    val activeToken: Long? get() = session.activeToken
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

    /** Cancels and clears the active request only if its token matches [token]. */
    fun cancelIfTokenMatches(token: Long): Boolean {
        if (session.activeToken != token) return false
        stopIfBusy()
        session.clearActiveRequest()
        return true
    }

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
     * Loads [targetUrl] as a clean full-document navigation (stripping any `#fragment` so the
     * WebView always creates a fresh document instead of doing a same-document hash scroll).
     * The native reader handles `#fragment` jumps directly.
     */
    fun navigate(targetUrl: String, purpose: HiddenLoadPurpose) {
        val targetKey = ReaderSessionController.normalizeCacheKey(targetUrl)
        Log.d(TAG, "navigate purpose=$purpose target=$targetKey")
        webView.loadUrl(targetKey)
    }

    companion object {
        const val TAG = "LibraryProxyReader"
    }
}
