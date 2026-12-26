package app.libraryproxyreader.data

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import app.libraryproxyreader.reader.BookDetails
import app.libraryproxyreader.reader.BookInfo
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.reader.TocEntry
import app.libraryproxyreader.util.UrlUtils
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Loads a book's catalog entry and table of contents from the O'Reilly API with the engine
 * WebView's session cookies, so the engine itself stays free. Results are kept in memory.
 */
class BookDetailsRepository {

    /** Null means that part couldn't be loaded; [contents] is empty when it wasn't asked for. */
    data class Result(val info: BookInfo?, val contents: List<TocEntry>?)

    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Only touched on the main thread. */
    private val infoCache = mutableMapOf<String, BookInfo>()
    private val contentsCache = mutableMapOf<String, List<TocEntry>>()

    /**
     * Calls [onResult] on the main thread.
     * @param overviewUrl the book's overview URL on the signed-in origin.
     * @param needContents false when the caller already has the table of contents.
     */
    fun load(overviewUrl: String, needContents: Boolean, userAgent: String, onResult: (Result) -> Unit) {
        val origin = UrlUtils.originOf(Uri.parse(overviewUrl))
        val isbn = ReaderSessionController.extractBookIsbn(overviewUrl)
        if (origin == null || isbn.isBlank() || !UrlUtils.isOreillyHost(UrlUtils.hostOf(overviewUrl))) {
            onResult(Result(null, null))
            return
        }
        val cachedInfo = infoCache[overviewUrl]
        val cachedContents = contentsCache[overviewUrl]
        // Don't queue a book that is already known behind slow requests for another.
        if (cachedInfo != null && (!needContents || cachedContents != null)) {
            onResult(Result(cachedInfo, if (needContents) cachedContents else emptyList()))
            return
        }
        executor.execute {
            val info = cachedInfo ?: get(
                "$origin/api/v2/search/?query=${Uri.encode(isbn)}&limit=5&formats=book", userAgent
            )?.let { BookDetails.parseSearchResponse(it, isbn) }
            val contents = when {
                !needContents -> emptyList()
                cachedContents != null -> cachedContents
                else -> get(
                    "$origin/api/v2/epubs/urn:orm:book:${Uri.encode(isbn)}/table-of-contents/", userAgent
                )?.let { BookDetails.parseContents(it, overviewUrl) }
            }
            mainHandler.post {
                if (info != null) infoCache[overviewUrl] = info
                if (!contents.isNullOrEmpty()) contentsCache[overviewUrl] = contents
                onResult(Result(info, contents))
            }
        }
    }

    fun release() {
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
    }

    /**
     * The JSON body at [url], or null. Redirects aren't followed: an expired session redirects
     * to a login page, and the cookie header must not travel to another host.
     */
    private fun get(url: String, userAgent: String): String? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", userAgent)
            CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
            if (conn.responseCode in 200..299 && conn.contentType.orEmpty().contains("json", ignoreCase = true)) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private companion object {
        const val TIMEOUT_MS = 8_000
    }
}
