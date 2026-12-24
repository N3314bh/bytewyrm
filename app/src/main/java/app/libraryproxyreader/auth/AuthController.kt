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

    /** "Log in" is running with the engine WebView hidden; the user stays on their current screen. */
    @Volatile
    var isSilentLogin = false
        private set

    /** The engine is driving a sign-in, visibly (manual login) or silently. */
    val isLoginInProgress: Boolean get() = isSilentLogin || state.uiMode == UiMode.AUTH

    private var subtitleBeforeLogin: CharSequence? = null

    // Failures are reported only once the redirect chain has stopped moving, so an intermediate
    // page can't claim a sign-in failed while it is still going to succeed.
    private val failureHandler = Handler(Looper.getMainLooper())
    private var stallFailure: Runnable? = null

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
        failureHandler.removeCallbacksAndMessages(null)
        stallFailure = null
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
        if (isSilentLogin) {
            showSigningInDialog()
            return
        }
        if (!prefs.hasConfiguredPortal) {
            showFirstRunPortalDialog()
            return
        }
        isAuthenticated = false
        prefs.isSessionVerified = false
        binding.toolbar.subtitle = SIGN_IN_REQUIRED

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
        if (isSilentLogin) {
            showSigningInDialog()
            return
        }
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
        val autoSubmit = prefs.autoLoginEnabled && creds.hasCredentials()
        if (!autoSubmit) {
            Toast.makeText(activity, R.string.reauth_toast, Toast.LENGTH_SHORT).show()
        }
        beginLibraryLogin(autoSubmit)
    }

    /**
     * Signs in through the library portal. With [autoSubmit] and saved credentials this happens
     * silently; otherwise the engine WebView is shown so the user can sign in there.
     */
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
        cancelSilentLogin()
        engine.cancel()
        onStartingLogin()

        cancelCapabilityCheck()
        cancelStallFailure()
        authPromptDialog?.dismiss()
        authPromptDialog = null
        pendingOneShotAutoLogin = autoSubmit
        manualLoginOnly = manualOnly
        resetAutoLoginThrottle()
        lastAutoLoginRedirectMs = 0L
        binding.sessionBanner.visibility = View.GONE
        if (autoSubmit && !manualOnly && creds.hasCredentials()) {
            startSilentLogin()
        } else {
            navigator.setUiMode(UiMode.AUTH)
            binding.toolbar.title = "Library Login"
            binding.toolbar.subtitle = null
        }
        binding.progressBar.visibility = View.VISIBLE
        engine.loadUrl(portalUrl)
    }

    private fun startSilentLogin() {
        engine.webView.stopLoading()
        isSilentLogin = true
        // Nothing else may use the engine until the session is verified again.
        isAuthenticated = false
        prefs.isSessionVerified = false
        // Leaving a visible manual login: go Home so the portal page is no longer on screen.
        if (state.uiMode == UiMode.AUTH) navigator.showLibraryHome()
        // INVISIBLE rather than GONE: the login page needs real layout for its form to be found.
        binding.swipeRefresh.visibility = View.INVISIBLE
        engine.setBlockNetworkImage(false)
        subtitleBeforeLogin = binding.toolbar.subtitle
        binding.toolbar.subtitle = activity.getString(R.string.signing_in)
        showSigningInToast()
        failureHandler.postDelayed({
            reportLoginFailure(R.string.login_failed_timeout)
        }, SILENT_LOGIN_DEADLINE_MS)
    }

    /** Stops a silent sign-in, leaving the user signed out. No-op if none is running. */
    fun cancelSilentLogin() {
        if (!isSilentLogin) return
        cancelCapabilityCheck()
        failureHandler.removeCallbacksAndMessages(null)
        stallFailure = null
        pendingOneShotAutoLogin = false
        engine.webView.stopLoading()
        finishSilentLogin()
    }

    private fun finishSilentLogin() {
        isSilentLogin = false
        failureHandler.removeCallbacksAndMessages(null)
        stallFailure = null
        binding.swipeRefresh.visibility = View.GONE
        binding.progressBar.visibility = View.GONE
        engine.setBlockNetworkImage(true)
        val shown = binding.toolbar.subtitle?.toString()
        if (shown == activity.getString(R.string.signing_in) || shown == SIGN_IN_REQUIRED) {
            // The saved subtitle is usually the prompt's "Sign in required"; don't bring it back.
            binding.toolbar.subtitle = if (state.uiMode == UiMode.HOME) {
                "My Library"
            } else {
                subtitleBeforeLogin?.takeUnless { it.toString() == SIGN_IN_REQUIRED }
            }
        }
    }

    private fun showSigningInToast() {
        Toast.makeText(activity, R.string.signing_in, Toast.LENGTH_SHORT).show()
    }

    private fun showSigningInDialog() {
        if (authPromptDialog?.isShowing == true) return
        authPromptDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.signing_in)
            .setPositiveButton(R.string.keep_waiting, null)
            .setNeutralButton("Manual login") { _, _ -> beginLibraryLogin(autoSubmit = false, manualOnly = true) }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancelSilentLogin()
                binding.toolbar.subtitle = SIGN_IN_REQUIRED
            }
            .create().also { dialog ->
                dialog.setOnDismissListener { if (authPromptDialog === dialog) authPromptDialog = null }
                dialog.show()
            }
    }

    /** Reports [message] unless another navigation or a successful check happens first. */
    private fun scheduleStallFailure(
        message: Int,
        delayMs: Long = LOGIN_STALL_MS,
        canRetry: Boolean = true
    ) {
        cancelStallFailure()
        val failure = Runnable {
            stallFailure = null
            reportLoginFailure(message, canRetry)
        }
        stallFailure = failure
        failureHandler.postDelayed(failure, delayMs)
    }

    /** Called whenever sign-in makes progress (e.g. a new page starts loading). */
    fun cancelStallFailure() {
        stallFailure?.let(failureHandler::removeCallbacks)
        stallFailure = null
    }

    private fun reportLoginFailure(message: Int, canRetry: Boolean = true) {
        if (!isLoginInProgress) return
        cancelStallFailure()
        binding.progressBar.visibility = View.GONE
        if (!isSilentLogin) {
            // Re-login resubmits credentials, which a suspended proxy must not receive.
            if (message != R.string.login_failed_suspended) {
                binding.sessionBanner.visibility = View.VISIBLE
            }
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            return
        }
        cancelSilentLogin()
        binding.toolbar.subtitle = SIGN_IN_REQUIRED
        if (activity.isFinishing || activity.isDestroyed) return
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.login_failed_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton("Manual login") { _, _ -> beginLibraryLogin(autoSubmit = false, manualOnly = true) }
            .setNegativeButton(android.R.string.cancel, null)
        if (canRetry) {
            builder.setNeutralButton(R.string.try_again) { _, _ -> beginLibraryLogin(autoSubmit = true) }
        }
        authPromptDialog?.dismiss()
        authPromptDialog = builder.create().also { dialog ->
            dialog.setOnDismissListener { if (authPromptDialog === dialog) authPromptDialog = null }
            dialog.show()
        }
    }

    /** A silent sign-in can't recover from a network error on its own. */
    fun onSilentLoadError() = reportLoginFailure(R.string.login_failed_network)

    /** Called when returning from Settings/Bookmarks/History: retry auto-login or re-prompt. */
    fun onReturnedToMainScreen() {
        if (isSilentLogin) return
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
            scheduleStallFailure(R.string.login_failed_rejected, canRetry = false)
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
        setEngineVisible(false)
        val now = System.currentTimeMillis()
        if (now - lastAutoLoginRedirectMs > AUTO_LOGIN_WINDOW_MS) {
            lastAutoLoginRedirectMs = now
            engine.loadUrl(prefs.libraryPortalUrl)
        } else {
            pendingOneShotAutoLogin = false
            scheduleStallFailure(R.string.login_failed_incomplete)
        }
    }

    /** An AUTH landing page cannot complete login on its own (e.g. temporary-access interstitial). */
    fun onAuthDeadEnd() {
        setEngineVisible(false)
        scheduleStallFailure(R.string.login_failed_incomplete)
    }

    /** A library login / SSO / CAPTCHA page finished loading: show it and watch for proxy suspension. */
    fun onLibraryPageShown(view: WebView?) {
        setEngineVisible(true)
        // Silently, a page that never moves on is waiting for input the user can't see.
        if (isSilentLogin && stallFailure == null) {
            scheduleStallFailure(R.string.login_failed_needs_input)
        }
        view?.evaluateJavascript(ReaderScriptInjector.buildDetectProxySuspensionScript()) { res ->
            if (res == "true") {
                activity.runOnUiThread {
                    pendingOneShotAutoLogin = false
                    reportLoginFailure(R.string.login_failed_suspended, canRetry = false)
                }
            }
        }
    }

    /** Shows or hides the engine during a manual login; a silent one never shows it. */
    private fun setEngineVisible(visible: Boolean) {
        if (isSilentLogin) return
        binding.swipeRefresh.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    private fun resetAutoLoginThrottle() {
        autoLoginAttemptsInWindow = 0
        lastAutoLoginAttemptMs = 0L
    }

    // endregion

    // region Bridge events

    fun onSessionMaybeExpired() {
        if (!prefs.hasConfiguredPortal || isLoginInProgress || !isAuthenticated) return
        isAuthenticated = false
        val now = System.currentTimeMillis()
        if (now - lastSessionExpiredRepromptMs > SESSION_EXPIRED_REPROMPT_MS) {
            lastSessionExpiredRepromptMs = now
            // Resume only what is open or loading; on Home, currentUrl may be a deleted book.
            val currentUrl = when {
                engine.activePurpose == app.libraryproxyreader.reader.HiddenLoadPurpose.DISPLAY ->
                    engine.activeUrl.orEmpty()
                state.uiMode == UiMode.READER -> state.currentUrl
                else -> ""
            }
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
        if (status == "submitted") {
            cancelStallFailure()
            if (isSilentLogin) {
                scheduleStallFailure(R.string.login_failed_timeout, SUBMITTED_STALL_MS)
                return
            }
        } else if (isSilentLogin) {
            // The user can't complete this on a hidden page; offer manual login if it stays there.
            scheduleStallFailure(R.string.login_failed_needs_input, VERIFICATION_STALL_MS)
            return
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
        cancelStallFailure()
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
        if (!isLoginInProgress || pendingCapabilityCheckUrl != url) return true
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
                        setEngineVisible(false)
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
            scheduleStallFailure(R.string.session_verify_failed_toast)
        }
    }

    private fun markAuthenticatedAndResume(landedUrl: String) {
        cancelCapabilityCheck()
        cancelStallFailure()
        val wasSilent = isSilentLogin
        if (wasSilent) finishSilentLogin()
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
            wasSilent -> {
                navigator.refreshLibraryHomeIfShowing()
                Toast.makeText(activity, R.string.signed_in, Toast.LENGTH_SHORT).show()
            }
            else -> navigator.showLibraryHome()
        }
    }

    // endregion

    companion object {
        private const val SIGN_IN_REQUIRED = "Sign in required"
        private const val SUBMITTED_STALL_MS = 30_000L
        private const val AUTO_LOGIN_WINDOW_MS = 30_000L
        private const val MAX_AUTO_LOGIN_ATTEMPTS = 2
        private const val SESSION_EXPIRED_REPROMPT_MS = 20_000L
        private const val CAPABILITY_POLL_ATTEMPTS = 14
        private const val CAPABILITY_POLL_INTERVAL_MS = 450L
        private const val CAPABILITY_RETRY_DELAY_MS = 1_500L
        private const val MAX_CAPABILITY_RETRIES = 3
        private const val LOGIN_STALL_MS = 15_000L
        private const val VERIFICATION_STALL_MS = 8_000L
        private const val SILENT_LOGIN_DEADLINE_MS = 60_000L
    }
}
