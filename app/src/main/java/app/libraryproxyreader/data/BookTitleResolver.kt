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
 * Sets history titles to the book's catalog title from the O'Reilly search API, using the engine
 * WebView's session cookies: a stored title may be a chapter's name. Bookmarks are renamed too
 * when theirs is only the URL slug. Each book is attempted at most once per app session.
 */
class BookTitleResolver(private val db: ReaderDatabase) {

    /** Only touched on the main thread. */
    private val attemptedBookKeys = mutableSetOf<String>()
    private val failedAttempts = mutableMapOf<String, Int>()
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

        val toFetch = mutableListOf<Triple<String, String, String>>()
        for ((url, _) in entries) {
            val bookKey = ReaderSessionController.extractBookKey(url).lowercase()
            val isbn = ReaderSessionController.extractBookIsbn(url)
            if (bookKey.isBlank() || isbn.isBlank() || bookKey in attemptedBookKeys) continue
            attemptedBookKeys.add(bookKey)
            toFetch.add(Triple(bookKey, isbn, ReaderSessionController.extractBookTitle("", url)))
        }
        if (toFetch.isEmpty()) return

        Thread {
            var updatedAny = false
            for ((bookKey, isbn, slug) in toFetch) {
                val apiUrl = "$origin/api/v2/search/?query=${Uri.encode(isbn)}&limit=1&formats=book"
                val resolvedTitle = fetchFullBookTitle(apiUrl)
                if (!resolvedTitle.isNullOrBlank()) {
                    db.updateHistoryTitleByKey(bookKey, resolvedTitle)
                    db.updateSlugBookmarkTitles(bookKey, slug, resolvedTitle)
                    updatedAny = true
                } else {
                    // Try once more on a later refresh: the session may just have expired.
                    mainHandler.post {
                        val failures = (failedAttempts[bookKey] ?: 0) + 1
                        failedAttempts[bookKey] = failures
                        if (failures < 2) attemptedBookKeys.remove(bookKey)
                    }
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
