package app.libraryproxyreader.web

import android.net.Uri
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.util.UrlUtils

/** What kind of page the hidden engine WebView just landed on. */
data class EnginePage(
    val url: String,
    val uri: Uri,
    val host: String,
    val isOreilly: Boolean,
    val isLoginUrl: Boolean,
    val isTempAccess: Boolean,
    /** An O'Reilly learning host (not the `www` marketing site), e.g. a proxied `learning-oreilly-com`. */
    val isLearningHost: Boolean,
    val isBookOverview: Boolean,
    val isChapter: Boolean
) {
    /** A real, signed-in O'Reilly page: not a login page or temporary-access interstitial. */
    val isUsableOreilly: Boolean get() = isOreilly && !isLoginUrl && !isTempAccess

    companion object {
        fun classify(url: String): EnginePage {
            val uri = Uri.parse(url)
            val host = uri.host?.lowercase().orEmpty()
            val isOreilly = UrlUtils.isOreillyHost(host)
            val isLoginUrl = url.contains("/login", ignoreCase = true) ||
                url.contains("/member/login", ignoreCase = true)
            val isTempAccess = url.contains("temporary-access", ignoreCase = true)
            val isBookOverview = isOreilly && !isTempAccess && !isLoginUrl &&
                ReaderSessionController.isBookOverviewUrl(url)
            val isChapter = isOreilly && !isTempAccess && !isLoginUrl && !isBookOverview &&
                url.contains("/library/view/", ignoreCase = true)
            return EnginePage(
                url = url,
                uri = uri,
                host = host,
                isOreilly = isOreilly,
                isLoginUrl = isLoginUrl,
                isTempAccess = isTempAccess,
                isLearningHost = isOreilly && !host.startsWith("www.") && !host.startsWith("www-"),
                isBookOverview = isBookOverview,
                isChapter = isChapter
            )
        }
    }
}
