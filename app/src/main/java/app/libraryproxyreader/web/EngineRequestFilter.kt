package app.libraryproxyreader.web

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Decides which requests the hidden engine WebView may skip so chapters render faster.
 * Only well-known third-party analytics/telemetry/chat hosts are blocked; O'Reilly, library
 * proxies, SSO and CAPTCHA providers are never touched.
 */
object EngineRequestFilter {

    private val BLOCKED_TRACKER_DOMAINS = setOf(
        "google-analytics.com",
        "googletagmanager.com",
        "doubleclick.net",
        "hotjar.com",
        "segment.io",
        "segment.com",
        "intercom.io",
        "intercomcdn.com",
        "sentry.io",
        "fullstory.com",
        "mixpanel.com",
        "amplitude.com",
        "qualtrics.com",
        "optimizely.com",
        "newrelic.com",
        "nr-data.net"
    )

    /** Fonts and media the native reader never needs from the hidden engine. */
    private val NON_ESSENTIAL_EXTENSIONS = listOf(
        ".woff2", ".woff", ".ttf", ".otf", ".eot",
        ".mp4", ".webm", ".m3u8", ".mp3", ".m4a", ".wav"
    )

    fun isBlockedTrackerHost(host: String): Boolean =
        BLOCKED_TRACKER_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }

    fun isNonEssentialAsset(path: String): Boolean =
        path.isNotBlank() && NON_ESSENTIAL_EXTENSIONS.any { path.endsWith(it) }

    /**
     * @param skipHeavyAssets true while the engine is hidden (fonts/media are wasted work);
     *   false while the user is looking at a login page.
     */
    fun shouldBlock(host: String, path: String, skipHeavyAssets: Boolean): Boolean =
        (host.isNotBlank() && isBlockedTrackerHost(host)) ||
            (skipHeavyAssets && isNonEssentialAsset(path))

    fun emptyResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        204,
        "No Content",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0))
    )
}
