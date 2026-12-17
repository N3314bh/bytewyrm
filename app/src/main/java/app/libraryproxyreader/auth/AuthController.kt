package app.libraryproxyreader.auth

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebView
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.AppNavigator
import app.libraryproxyreader.AppState
import app.libraryproxyreader.R
import app.libraryproxyreader.UiMode
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.data.SecureCredentials
import app.libraryproxyreader.databinding.ActivityMainBinding
import app.libraryproxyreader.util.DeepLinks
import app.libraryproxyreader.util.UrlUtils
import app.libraryproxyreader.web.HiddenEngine
import app.libraryproxyreader.web.ReaderScriptInjector
import org.json.JSONObject

/**
 * Hard auth gate for the app: O'Reilly content is only reachable after the user signs in
 * through their library portal. Owns the sign-in prompts, library-login flow, credential
 * auto-fill (with loop protection), and session verification.
 */
class AuthController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: ReaderPreferences,
    private val creds: SecureCredentials,
    private val state: AppState,
    private val engine: HiddenEngine,
    private val navigator: AppNavigator,
    private val onStartingLogin: () -> Unit = {},
    private val onConsumePendingSearch: (run: Boolean) -> Boolean = { false }
) {
    var isAuthenticated = false

    /** Chapter to reopen once sign-in completes (e.g. the session expired mid-book). */
    var pendingResumeUrl: String? = null

    /** Deep link that arrived before the user was signed in. Takes priority over [pendingResumeUrl]. */
    var pendingDeepLinkUrl: String? = null

    private var pendingOneShotAutoLogin = false
    private var manualLoginOnly = false
    private var pendingCapabilityCheckUrl = ""
    private var capabilityRetryCount = 0
    private var authPromptDialog: AlertDialog? = null

    // Loop protection so a misbehaving portal / EZproxy can't suspend the user's account.
    private var lastAutoLoginAttemptMs = 0L
    private var autoLoginAttemptsInWindow = 0
    private var lastAutoLoginRedirectMs = 0L
    private var lastSessionExpiredRepromptMs = 0L

    private val handler = Handler(Looper.getMainLooper())

    private val isAutoLoginArmed: Boolean
        get() = !manualLoginOnly && (prefs.autoLoginEnabled || pendingOneShotAutoLogin) && creds.hasCredentials()

    fun release() {
        handler.removeCallbacksAndMessages(null)
        authPromptDialog?.dismiss()
        authPromptDialog = null
    }

    /** Returns true if signed in; otherwise shows the sign-in prompt. */
    fun requireAuthenticated(): Boolean {
        if (isAuthenticated) return true
        showAuthRequiredPrompt()
        return false
    }

    /** Marks the session lost and remembers [resumeUrl] (if any) to reopen after sign-in. */
    fun invalidateSession(resumeUrl: String?) {
        if (!resumeUrl.isNullOrBlank()) {
            pendingResumeUrl = resumeUrl
        }
        isAuthenticated = false
    }

    /** True for the configured library portal URL or another page on the portal's host. */
    fun isPortalLoginTarget(url: String): Boolean {
        val portal = prefs.libraryPortalUrl.trim()
        if (portal.isBlank()) return false
        val normalizedPortal = UrlUtils.normalizeUrl(portal)
        val portalHost = UrlUtils.hostOf(normalizedPortal)
        val targetHost = UrlUtils.hostOf(url)
        return url.equals(normalizedPortal, ignoreCase = true) ||
            (portalHost.isNotBlank() && !UrlUtils.isOreillyHost(targetHost) && targetHost == portalHost)
    }

    // region Prompts

    fun showAuthRequiredPrompt() {
        if (activity.isFinishing || activity.isDestroyed) return
        if (authPromptDialog?.isShowing == true) return
        if (!prefs.hasConfiguredPortal) {
            showFirstRunPortalDialog()
            return
        }
        isAuthenticated = false
        prefs.isSessionVerified = false
        binding.toolbar.subtitle = "Sign in required"

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Library sign-in required")
            .setCancelable(false)

        if (creds.hasCredentials()) {
            builder
                .setMessage("You are not signed in to your library. Saved credentials were found — would you like to log in now?")
                .setPositiveButton("Log in") { _, _ -> beginLibraryLogin(autoSubmit = true) }
                .setNegativeButton("Manual login") { _, _ -> beginLibraryLogin(autoSubmit = false, manualOnly = true) }
                .setNeutralButton(R.string.action_settings) { _, _ -> navigator.openSettings() }
        } else {
            builder
                .setMessage("Please sign in through your library portal to access books and search.")
                .setPositiveButton("Log in") { _, _ -> beginLibraryLogin(autoSubmit = false) }
                .setNeutralButton(R.string.action_settings) { _, _ -> navigator.openSettings() }
        }
        authPromptDialog = builder.create().also {
            it.setOnDismissListener { authPromptDialog = null }
            it.show()
        }
    }

    fun showFirstRunPortalDialog() {
        val input = EditText(activity).apply {
            hint = "https://ezproxy.yourlibrary.org/login?url=https://learning.oreilly.com"
            setText(prefs.libraryPortalUrl)
            setPadding(48, 32, 48, 24)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.setup_portal_title)
            .setMessage(R.string.setup_portal_message)
            .setView(input)
            .setCancelable(false)
            .setPositiveButton(R.string.save) { _, _ ->
                val entered = input.text?.toString()?.trim().orEmpty()
                if (entered.isNotBlank()) {
                    prefs.libraryPortalUrl = UrlUtils.normalizeUrl(entered)
                    beginLibraryLogin(autoSubmit = false)
                } else {
                    showFirstRunPortalDialog()
                }
            }
            .setNegativeButton(R.string.action_settings) { _, _ -> navigator.openSettings() }
            .show()
    }

    // endregion

    // region Login flow

    fun reauthViaLibraryPortal() {
        if (prefs.libraryPortalUrl.isBlank()) {
            showFirstRunPortalDialog()
            return
        }
        binding.sessionBanner.visibility = View.GONE
        if (creds.hasCredentials() && !prefs.autoLoginEnabled) {
            isAuthenticated = false
            showAuthRequiredPrompt()
            return
        }
        Toast.makeText(activity, R.string.reauth_toast, Toast.LENGTH_SHORT).show()
        beginLibraryLogin(autoSubmit = prefs.autoLoginEnabled && creds.hasCredentials())
    }

    /** Shows the engine WebView on the library portal so the user can sign in. */
    fun beginLibraryLogin(autoSubmit: Boolean, manualOnly: Boolean = false) {
        val portal = prefs.libraryPortalUrl
        if (portal.isBlank()) {
            showFirstRunPortalDialog()
            return
        }
        val portalUrl = UrlUtils.normalizeUrl(portal)
        val portalHost = UrlUtils.hostOf(portalUrl)
        if (portalHost.isNotBlank() && prefs.lastPortalHost.isNotBlank() && portalHost != prefs.lastPortalHost) {
            // User switched to a different library portal — clear the stale O'Reilly proxy origin.
            prefs.lastOreillyOrigin = ""
            prefs.isSessionVerified = false
        }
        if (portalHost.isNotBlank()) {
            prefs.lastPortalHost = portalHost
        }
        // Cancel any in-flight engine load (and preserve a DISPLAY chapter target) so the portal
        // page can never be misclassified as a missed chapter or replaced by an SPA fallback timer.
        if (engine.activePurpose == app.libraryproxyreader.reader.HiddenLoadPurpose.DISPLAY) {
            val active = engine.activeUrl
            if (pendingResumeUrl.isNullOrBlank() && !active.isNullOrBlank()) {
                pendingResumeUrl = active
            }
        }
        engine.cancel()
        onStartingLogin()

        cancelCapabilityCheck()
        authPromptDialog?.dismiss()
        authPromptDialog = null
        pendingOneShotAutoLogin = autoSubmit
        manualLoginOnly = manualOnly
        resetAutoLoginThrottle()
        lastAutoLoginRedirectMs = 0L
        binding.sessionBanner.visibility = View.GONE
        navigator.setUiMode(UiMode.AUTH)
        binding.toolbar.title = "Library Login"
        binding.toolbar.subtitle = null
        binding.progressBar.visibility = View.VISIBLE
        engine.loadUrl(portalUrl)
    }

    /** Called when returning from Settings/Bookmarks/History: retry auto-login or re-prompt. */
    fun onReturnedToMainScreen() {
        if (state.uiMode == UiMode.AUTH && isAutoLoginArmed) {
            val engineUrl = engine.pageUrl
            if (engineUrl.isNotBlank()) {
                resetAutoLoginThrottle()
                maybeRunAutoLogin(engine.webView, engineUrl)
            }
        } else if (!isAuthenticated && state.uiMode != UiMode.AUTH && prefs.hasConfiguredPortal) {
            showAuthRequiredPrompt()
        }
    }

    /**
     * Fills and submits the library login form on [url] if auto-login is armed. Only ever
     * sends credentials to the configured portal / allowed proxy hosts, never to O'Reilly
     * or unrelated domains, and at most twice per 30 seconds.
     */
    fun maybeRunAutoLogin(view: WebView?, url: String) {
        if (!isAutoLoginArmed) return
        // Never re-submit credentials on an EZproxy ticket callback URL.
        if (url.contains("ticket=", ignoreCase = true)) return
        val host = UrlUtils.hostOf(url)
        if (host.isBlank() || UrlUtils.isOreillyHost(host)) return
        val allowed = prefs.allowedHosts().filterNot { UrlUtils.isOreillyHost(it) }
        val isLibraryHost = allowed.any { domain -> host == domain || host.endsWith(".$domain") }
        if (!isLibraryHost) return

        val now = System.currentTimeMillis()
        if (now - lastAutoLoginAttemptMs > AUTO_LOGIN_WINDOW_MS) {
            autoLoginAttemptsInWindow = 0
        }
        if (autoLoginAttemptsInWindow >= MAX_AUTO_LOGIN_ATTEMPTS) {
            binding.sessionBanner.visibility = View.VISIBLE
            return
        }

        val script = ReaderScriptInjector.buildAutoLoginScript(
            username = creds.username,
            password = creds.password,
            userSelector = prefs.autoLoginUserSelector,
            passSelector = prefs.autoLoginPassSelector,
            submitSelector = prefs.autoLoginSubmitSelector
        )
        view?.evaluateJavascript(script, null)
    }

    /**
     * The engine landed on O'Reilly's own login page while signing in. Never show it: bounce
     * back to the library portal, throttled so EZproxy can't suspend the account in a loop.
     */
    fun bounceOreillyLoginToPortal() {
        binding.swipeRefresh.visibility = View.INVISIBLE
        val now = System.currentTimeMillis()
        if (now - lastAutoLoginRedirectMs > AUTO_LOGIN_WINDOW_MS) {
            lastAutoLoginRedirectMs = now
            engine.loadUrl(prefs.libraryPortalUrl)
        } else {
            pendingOneShotAutoLogin = false
            binding.progressBar.visibility = View.GONE
            binding.sessionBanner.visibility = View.VISIBLE
            Toast.makeText(
                activity,
                "Login could not complete — please try again in a few minutes.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** An AUTH landing page cannot complete login on its own (e.g. temporary-access interstitial). */
    fun onAuthDeadEnd() {
        binding.swipeRefresh.visibility = View.INVISIBLE
        binding.progressBar.visibility = View.GONE
        binding.sessionBanner.visibility = View.VISIBLE
    }

    /** A library login / SSO / CAPTCHA page finished loading: show it and watch for proxy suspension. */
    fun onLibraryPageShown(view: WebView?) {
        binding.swipeRefresh.visibility = View.VISIBLE
        view?.evaluateJavascript(ReaderScriptInjector.buildDetectProxySuspensionScript()) { res ->
            if (res == "true") {
                activity.runOnUiThread {
                    pendingOneShotAutoLogin = false
                    binding.progressBar.visibility = View.GONE
                    Toast.makeText(
                        activity,
                        "Your library proxy temporarily suspended logins after too many attempts. Please wait a few minutes and try again.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun resetAutoLoginThrottle() {
        autoLoginAttemptsInWindow = 0
        lastAutoLoginAttemptMs = 0L
    }

    // endregion

    // region Bridge events

    fun onSessionMaybeExpired() {
        if (!prefs.hasConfiguredPortal || state.uiMode == UiMode.AUTH || !isAuthenticated) return
        isAuthenticated = false
        val now = System.currentTimeMillis()
        if (now - lastSessionExpiredRepromptMs > SESSION_EXPIRED_REPROMPT_MS) {
            lastSessionExpiredRepromptMs = now
            val currentUrl = state.currentUrl
            if (pendingResumeUrl.isNullOrBlank() &&
                UrlUtils.isOreillyHost(UrlUtils.hostOf(currentUrl)) &&
                currentUrl.contains("/library/view/", ignoreCase = true) &&
                !currentUrl.contains("temporary-access", ignoreCase = true) &&
                !currentUrl.contains("/login", ignoreCase = true)
            ) {
                pendingResumeUrl = currentUrl
            }
            showAuthRequiredPrompt()
        } else {
            binding.sessionBanner.visibility = View.VISIBLE
        }
    }

    fun onAutoLoginStatus(status: String) {
        val (message, length) = when (status) {
            "captcha" -> "Please complete the verification check to finish signing in." to Toast.LENGTH_LONG
            "mfa" -> "Please enter your verification code to finish signing in." to Toast.LENGTH_LONG
            "submitted" -> {
                val now = System.currentTimeMillis()
                if (now - lastAutoLoginAttemptMs > AUTO_LOGIN_WINDOW_MS) {
                    autoLoginAttemptsInWindow = 0
                }
                autoLoginAttemptsInWindow++
                lastAutoLoginAttemptMs = now
                "Auto-signing in to your library portal…" to Toast.LENGTH_SHORT
            }
            else -> return
        }
        Toast.makeText(activity, message, length).show()
    }

    // endregion

    // region Session verification

    fun saveActiveOreillyOrigin(uri: Uri) {
        UrlUtils.originOf(uri)?.let { prefs.lastOreillyOrigin = it }
    }

    /** Cancels any in-flight capability check (e.g. when the WebView navigates or reloads). */
    fun cancelCapabilityCheck() {
        handler.removeCallbacksAndMessages(null)
        pendingCapabilityCheckUrl = ""
        capabilityRetryCount = 0
    }

    /**
     * The engine reached an O'Reilly page during sign-in. Confirm the session actually works
     * (rather than trusting the URL) before unlocking the app.
     */
    fun verifySessionCapability(view: WebView?, url: String) {
        if (view == null || url.isBlank()) return
        if (pendingCapabilityCheckUrl == url) return
        cancelCapabilityCheck()
        pendingCapabilityCheckUrl = url
        startCapabilityCheck(view, url)
    }

    private fun startCapabilityCheck(view: WebView, url: String) {
        if (isCapabilityCheckStale(view, url)) return
        view.evaluateJavascript(ReaderScriptInjector.buildResetCapabilityResultScript(), null)
        view.evaluateJavascript(ReaderScriptInjector.buildSessionCapabilityCheckScript(), null)
        pollCapabilityResult(view, url, attemptsLeft = CAPABILITY_POLL_ATTEMPTS)
    }

    private fun isCapabilityCheckStale(view: WebView, url: String): Boolean {
        if (state.uiMode != UiMode.AUTH || pendingCapabilityCheckUrl != url) return true
        val currentUrl = view.url.orEmpty()
        // Compare host rather than full URL: O'Reilly's SPA may call history.pushState/replaceState
        // without triggering onPageStarted; real navigations and reloads already cancel in onPageStarted.
        if (currentUrl.isNotBlank() && UrlUtils.hostOf(currentUrl) != UrlUtils.hostOf(url)) {
            cancelCapabilityCheck()
            return true
        }
        return false
    }

    private fun pollCapabilityResult(view: WebView, url: String, attemptsLeft: Int) {
        if (isCapabilityCheckStale(view, url)) return
        view.evaluateJavascript(ReaderScriptInjector.buildReadCapabilityResultScript()) { raw ->
            if (isCapabilityCheckStale(view, url)) return@evaluateJavascript
            val cleaned = runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrDefault("")
            when {
                cleaned.isNotBlank() -> {
                    val obj = runCatching { JSONObject(cleaned) }.getOrNull()
                    val ok = obj?.optBoolean("ok", false) == true
                    val origin = obj?.optString("origin").orEmpty()
                    if (ok) {
                        cancelCapabilityCheck()
                        saveActiveOreillyOrigin(Uri.parse(origin.ifBlank { url }))
                        binding.progressBar.visibility = View.GONE
                        markAuthenticatedAndResume(url)
                    } else {
                        // Not yet authenticated (e.g. an interstitial like /library-access/).
                        // Keep O'Reilly UI hidden and retry once before surfacing the error banner.
                        binding.swipeRefresh.visibility = View.INVISIBLE
                        retryOrFailCapabilityCheck(view, url)
                    }
                }
                attemptsLeft > 0 -> handler.postDelayed({
                    pollCapabilityResult(view, url, attemptsLeft - 1)
                }, CAPABILITY_POLL_INTERVAL_MS)
                else -> retryOrFailCapabilityCheck(view, url)
            }
        }
    }

    private fun retryOrFailCapabilityCheck(view: WebView, url: String) {
        if (isCapabilityCheckStale(view, url)) return
        if (capabilityRetryCount < MAX_CAPABILITY_RETRIES) {
            capabilityRetryCount++
            handler.postDelayed({
                if (!isCapabilityCheckStale(view, url)) {
                    startCapabilityCheck(view, url)
                }
            }, CAPABILITY_RETRY_DELAY_MS)
        } else {
            cancelCapabilityCheck()
            binding.progressBar.visibility = View.GONE
            binding.sessionBanner.visibility = View.VISIBLE
            Toast.makeText(
                activity,
                R.string.session_verify_failed_toast,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun markAuthenticatedAndResume(landedUrl: String) {
        cancelCapabilityCheck()
        isAuthenticated = true
        prefs.isSessionVerified = true
        pendingOneShotAutoLogin = false
        manualLoginOnly = false
        authPromptDialog?.dismiss()
        authPromptDialog = null
        binding.swipeRefresh.visibility = View.GONE
        binding.progressBar.visibility = View.GONE

        val target = pendingDeepLinkUrl ?: pendingResumeUrl
        pendingDeepLinkUrl = null
        pendingResumeUrl = null

        when {
            !target.isNullOrBlank() -> {
                onConsumePendingSearch(false)
                navigator.openUrl(DeepLinks.rehomeAfterLogin(target, landedUrl, prefs.lastOreillyOrigin))
            }
            onConsumePendingSearch(true) -> Unit
            else -> navigator.showLibraryHome()
        }
    }

    // endregion

    companion object {
        private const val AUTO_LOGIN_WINDOW_MS = 30_000L
        private const val MAX_AUTO_LOGIN_ATTEMPTS = 2
        private const val SESSION_EXPIRED_REPROMPT_MS = 20_000L
        private const val CAPABILITY_POLL_ATTEMPTS = 14
        private const val CAPABILITY_POLL_INTERVAL_MS = 450L
        private const val CAPABILITY_RETRY_DELAY_MS = 1_500L
        private const val MAX_CAPABILITY_RETRIES = 1
    }
}
