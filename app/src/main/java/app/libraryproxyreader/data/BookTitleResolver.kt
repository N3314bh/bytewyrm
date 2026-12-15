package app.libraryproxyreader.data

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import app.libraryproxyreader.reader.ReaderSessionController
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Replaces slug-looking book titles in history/bookmarks (e.g. "learning-python") with the
 * real title from the O'Reilly search API, using the engine WebView's session cookies.
 * Each book is attempted at most once per app session.
 */
class BookTitleResolver(private val db: ReaderDatabase) {

    /** Only touched on the main thread. */
    private val attemptedBookKeys = mutableSetOf<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * @param entries `(url, storedTitle)` pairs to check.
     * @param activeOrigin the signed-in O'Reilly origin to query.
     * @param onTitlesUpdated invoked on the main thread if any title was updated.
     */
    fun backfill(
        entries: List<Pair<String, String>>,
        activeOrigin: String,
        onTitlesUpdated: () -> Unit
    ) {
        if (entries.isEmpty()) return
        val origin = activeOrigin.trim().trimEnd('/')
        if (origin.isBlank()) return

        val toFetch = mutableListOf<Pair<String, String>>()
        for ((url, rawTitle) in entries) {
            val bookKey = ReaderSessionController.extractBookKey(url).lowercase()
            val isbn = ReaderSessionController.extractBookIsbn(url)
            if (bookKey.isBlank() || isbn.isBlank() || bookKey in attemptedBookKeys) continue
            val displayed = ReaderSessionController.extractBookTitle(rawTitle, url)
            if (ReaderSessionController.isLikelySlugTitle(rawTitle, url) ||
                ReaderSessionController.isLikelySlugTitle(displayed, url)
            ) {
                attemptedBookKeys.add(bookKey)
                toFetch.add(bookKey to isbn)
            }
        }
        if (toFetch.isEmpty()) return

        Thread {
            var updatedAny = false
            for ((bookKey, isbn) in toFetch) {
                val apiUrl = "$origin/api/v2/search/?query=${Uri.encode(isbn)}&limit=1"
                val resolvedTitle = fetchFullBookTitle(apiUrl)
                if (!resolvedTitle.isNullOrBlank()) {
                    db.updateBookTitleByKey(bookKey, resolvedTitle)
                    updatedAny = true
                }
            }
            if (updatedAny) {
                mainHandler.post(onTitlesUpdated)
            }
        }.start()
    }

    private fun fetchFullBookTitle(apiUrl: String): String? = runCatching {
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            val cookie = runCatching { CookieManager.getInstance().getCookie(apiUrl) }.getOrNull()
            if (!cookie.isNullOrBlank()) {
                setRequestProperty("Cookie", cookie)
            }
        }
        try {
            if (conn.responseCode in 200..299 &&
                conn.contentType.orEmpty().lowercase().contains("json")
            ) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body).optJSONArray("results")
                    ?.optJSONObject(0)
                    ?.optString("title")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
