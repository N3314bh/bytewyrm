package app.libraryproxyreader.auth

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import app.libraryproxyreader.data.ReaderPreferences
import java.net.HttpURLConnection
import java.net.URL

/**
 * While the main screen is in front, keeps checking that the library session still works, so the
 * sign-in prompt appears as soon as it doesn't rather than at the next search or book.
 * Network trouble is ignored. All methods must be called on the main thread.
 */
class SessionMonitor(
    private val prefs: ReaderPreferences,
    private val auth: AuthController,
    private val confirmer: SessionConfirmer,
    private val userAgent: () -> String
) {
    private val handler = Handler(Looper.getMainLooper())

    /** Bumped by [stop], so a check that outlives it is ignored. */
    private var generation = 0
    private var running = false
    private var checking = false

    private val tick = Runnable { check() }

    /** Checks now, then every [INTERVAL_MS]. */
    fun start() {
        stop()
        running = true
        auth.promptDeclined = false
        // Posted so it runs after the screen has finished resuming.
        handler.post(tick)
    }

    fun stop() {
        running = false
        checking = false
        generation++
        handler.removeCallbacks(tick)
        confirmer.cancel()
    }

    /** A sign-in is starting: drop any check in flight so it can't act on the new session. */
    fun abandonCheck() {
        checking = false
        generation++
        confirmer.cancel()
        schedule(INTERVAL_MS)
    }

    /** Something just failed that a lost session would explain: don't wait for the next tick. */
    fun checkNow() {
        if (running && !checking) schedule(0)
    }

    private fun schedule(delayMs: Long) {
        if (!running) return
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, delayMs)
    }

    private fun check() {
        if (!prefs.hasConfiguredPortal || auth.isLoginInProgress) return schedule(INTERVAL_MS)
        if (!auth.isAuthenticated) {
            if (!auth.promptDeclined) auth.showAuthRequiredPrompt()
            return schedule(INTERVAL_MS)
        }
        val origin = prefs.lastOreillyOrigin.trim().trimEnd('/')
        if (origin.isBlank()) return schedule(INTERVAL_MS)
        if (checking) return
        checking = true
        val started = generation
        val agent = userAgent()
        Thread {
            val cookies = mutableListOf<Pair<String, String>>()
            val status = runCatching { probe("$origin$PROBE_PATH", agent, cookies) }
                .getOrDefault(SessionProbe.Status.UNKNOWN)
            handler.post { if (started == generation) onProbed(origin, agent, status, cookies) }
        }.start()
    }

    private fun onProbed(
        origin: String,
        agent: String,
        status: SessionProbe.Status,
        cookies: List<Pair<String, String>>
    ) {
        if (auth.isLoginInProgress || !auth.isAuthenticated) return finishCheck()
        // Keep cookies the proxy rotates, as the engine WebView would. Applied here, not on the
        // worker thread, so a late reply can't overwrite the cookies of a newer sign-in.
        cookies.forEach { (url, cookie) -> CookieManager.getInstance().setCookie(url, cookie) }
        if (status != SessionProbe.Status.SIGNED_OUT) return finishCheck()
        val started = generation
        confirmer.confirm(origin, agent) { confirmed ->
            if (started != generation) return@confirm
            if (confirmed == SessionProbe.Status.SIGNED_OUT && !auth.isLoginInProgress && auth.isAuthenticated) {
                auth.onSessionLost()
            }
            // The page load disagreed with the probe: don't repeat it every minute.
            finishCheck(if (confirmed == SessionProbe.Status.SIGNED_OUT) INTERVAL_MS else BACKOFF_MS)
        }
    }

    private fun finishCheck(nextDelayMs: Long = INTERVAL_MS) {
        checking = false
        schedule(nextDelayMs)
    }

    /** Follows redirects by hand so that a bounce to a login page is seen. */
    private fun probe(
        startUrl: String,
        agent: String,
        cookies: MutableList<Pair<String, String>>
    ): SessionProbe.Status {
        var url = startUrl
        repeat(MAX_REDIRECTS) {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.useCaches = false
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("User-Agent", agent)
                CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
                val step = SessionProbe.read(url, conn.responseCode, conn.getHeaderField("Location")) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                }
                if (step.follow != null || step.status == SessionProbe.Status.SIGNED_IN) {
                    conn.headerFields.entries
                        .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                        .flatMap { it.value }
                        .forEach { cookies.add(url to it) }
                }
                step.status?.let { return it }
                url = step.follow ?: return SessionProbe.Status.UNKNOWN
            } finally {
                conn.disconnect()
            }
        }
        return SessionProbe.Status.UNKNOWN
    }

    private companion object {
        const val PROBE_PATH = "/api/v2/search/?query=a&limit=1"
        const val INTERVAL_MS = 60_000L
        const val BACKOFF_MS = 10 * 60_000L
        const val TIMEOUT_MS = 8_000
        const val MAX_REDIRECTS = 8
    }
}
