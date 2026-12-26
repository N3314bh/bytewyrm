package app.libraryproxyreader.auth

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import app.libraryproxyreader.auth.SessionProbe.Status
import app.libraryproxyreader.web.EnginePage
import app.libraryproxyreader.web.ReaderScriptInjector
import org.json.JSONObject

/**
 * Second opinion on a suspected sign-out. Loads O'Reilly in a throwaway WebView, so proxy and SSO
 * redirects (including script-driven silent renewal) run as they would for the reader, without
 * disturbing the engine. Reports once, on the main thread, unless [cancel] is called first.
 */
class SessionConfirmer(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var onDone: ((Status) -> Unit)? = null

    private val settled = Runnable { inspect() }
    private val readResult = Runnable { readCapability() }
    private val timedOut = Runnable { finish(Status.UNKNOWN) }

    @SuppressLint("SetJavaScriptEnabled")
    fun confirm(origin: String, userAgent: String, callback: (Status) -> Unit) {
        cancel()
        onDone = callback
        val view = WebView(context)
        webView = view
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.blockNetworkImage = true
        view.settings.userAgentString = userAgent
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                handler.removeCallbacks(settled)
                handler.removeCallbacks(readResult)
            }

            override fun onPageFinished(v: WebView?, url: String?) {
                handler.removeCallbacks(settled)
                handler.removeCallbacks(readResult)
                handler.postDelayed(settled, SETTLE_MS)
            }

            override fun onReceivedError(v: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) finish(Status.UNKNOWN)
            }
        }
        handler.postDelayed(timedOut, TIMEOUT_MS)
        view.loadUrl("$origin/home/")
    }

    fun cancel() {
        onDone = null
        handler.removeCallbacksAndMessages(null)
        webView?.stopLoading()
        webView?.destroy()
        webView = null
    }

    /** The redirects have stopped: decide from where they ended. */
    private fun inspect() {
        val view = webView ?: return
        if (!EnginePage.classify(view.url.orEmpty()).isUsableOreilly) return finish(Status.SIGNED_OUT)
        view.evaluateJavascript(ReaderScriptInjector.buildSessionCapabilityCheckScript(), null)
        handler.postDelayed(readResult, CAPABILITY_WAIT_MS)
    }

    private fun readCapability() {
        webView?.evaluateJavascript(ReaderScriptInjector.buildReadCapabilityResultScript()) { raw ->
            val result = runCatching {
                JSONObject(JSONObject("{\"v\":$raw}").optString("v"))
            }.getOrNull()
            finish(
                when {
                    result?.optBoolean("ok") == true -> Status.SIGNED_IN
                    result?.optInt("status") == 401 -> Status.SIGNED_OUT
                    // Bot protection, an outage or a timeout: can't tell.
                    else -> Status.UNKNOWN
                }
            )
        }
    }

    private fun finish(status: Status) {
        val callback = onDone ?: return
        cancel()
        callback(status)
    }

    private companion object {
        const val SETTLE_MS = 3_000L
        const val CAPABILITY_WAIT_MS = 6_000L
        const val TIMEOUT_MS = 30_000L
    }
}
