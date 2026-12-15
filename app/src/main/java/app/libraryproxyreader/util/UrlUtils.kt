package app.libraryproxyreader.util

import android.net.Uri

object UrlUtils {

    /** Matches O'Reilly itself and EZproxy-rewritten hosts such as `learning-oreilly-com.ezproxy.lib.org`. */
    fun isOreillyHost(host: String): Boolean {
        val h = host.lowercase()
        return h.contains("oreilly.com") || h.contains("oreilly-com")
    }

    fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    /** Trims and adds `https://` when the user omitted a scheme. */
    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (isHttpUrl(trimmed)) trimmed else "https://$trimmed"
    }

    fun hostOf(url: String): String = Uri.parse(url).host?.lowercase().orEmpty()

    /** `scheme://host[:port]` with default ports omitted, or null when the URI has no scheme or host. */
    fun originOf(uri: Uri): String? {
        val host = uri.host?.lowercase().orEmpty()
        if (host.isBlank() || uri.scheme.isNullOrBlank()) return null
        val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
        return "${uri.scheme}://$host$portPart"
    }

    /** Moves [uri]'s path, query and fragment onto [origin], e.g. onto the user's EZproxy origin. */
    fun rehomeOntoOrigin(uri: Uri, origin: String): String = buildString {
        append(origin)
        append(uri.encodedPath.orEmpty())
        uri.encodedQuery?.let { append("?").append(it) }
        uri.encodedFragment?.let { append("#").append(it) }
    }
}
