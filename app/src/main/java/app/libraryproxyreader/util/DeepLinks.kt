package app.libraryproxyreader.util

import android.content.Intent
import android.net.Uri

object DeepLinks {

    /**
     * Returns the O'Reilly URL an incoming VIEW intent should open, or null if the intent isn't
     * an O'Reilly web link. Plain oreilly.com links are rewritten onto the user's active library
     * proxy origin so they open inside the library subscription instead of hitting a paywall.
     */
    fun extractTargetUrl(intent: Intent?, activeOrigin: String): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase().orEmpty()
        if (!UrlUtils.isOreillyHost(host)) return null

        return if (activeOrigin.isNotBlank() && !host.contains("oreilly-com")) {
            UrlUtils.rehomeOntoOrigin(uri, activeOrigin)
        } else {
            uri.toString()
        }
    }

    /**
     * After sign-in lands on a proxied origin, rewrite a pending plain-oreilly.com [target]
     * onto [activeOrigin]; otherwise return [target] unchanged.
     */
    fun rehomeAfterLogin(target: String, landedUrl: String, activeOrigin: String): String {
        val targetHost = UrlUtils.hostOf(target)
        val landedHost = UrlUtils.hostOf(landedUrl)
        val shouldRehome = activeOrigin.isNotBlank() &&
            UrlUtils.isOreillyHost(targetHost) &&
            !targetHost.contains("oreilly-com") &&
            landedHost.contains("oreilly-com")
        return if (shouldRehome) UrlUtils.rehomeOntoOrigin(Uri.parse(target), activeOrigin) else target
    }
}
