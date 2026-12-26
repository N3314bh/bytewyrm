package app.libraryproxyreader.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.libraryproxyreader.util.Perf
import app.libraryproxyreader.BookmarkEntry
import app.libraryproxyreader.HistoryEntry
import app.libraryproxyreader.reader.BookChapterMeta
import app.libraryproxyreader.reader.ReaderSessionController
import org.json.JSONObject

class ReaderDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_BOOKMARKS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                url TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                scroll_percent INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_HISTORY (
                url TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                scroll_percent INTEGER NOT NULL DEFAULT 0,
                last_visited_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createBookTocTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createBookTocTable(db)
        }
        if (oldVersion < 3) {
            // Invalidate flat v2 TOC caches so books re-fetch nested subsections once.
            db.execSQL("DELETE FROM $TABLE_BOOK_TOC")
        }
        if (oldVersion < 5) {
            // Invalidate cached TOCs so books with malformed pre-fix entries re-fetch cleanly.
            db.execSQL("DELETE FROM $TABLE_BOOK_TOC")
        }
    }

    private fun createBookTocTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_BOOK_TOC (
                book_key TEXT PRIMARY KEY,
                toc_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun saveBookToc(bookKey: String, rawJson: String) {
        if (bookKey.isBlank() || rawJson.isBlank()) return
        val values = ContentValues().apply {
            put("book_key", bookKey.lowercase())
            put("toc_json", rawJson)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(
            TABLE_BOOK_TOC,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun getBookToc(bookKey: String): String? {
        if (bookKey.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT toc_json FROM $TABLE_BOOK_TOC WHERE book_key = ? LIMIT 1",
            arrayOf(bookKey.lowercase())
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun isBookmarked(url: String): Boolean {
        val db = readableDatabase
        db.rawQuery(
            "SELECT 1 FROM $TABLE_BOOKMARKS WHERE url = ? LIMIT 1",
            arrayOf(url)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    fun upsertBookmark(url: String, title: String, scrollPercent: Int) {
        val values = ContentValues().apply {
            put("url", url)
            put("title", title.ifBlank { url })
            put("scroll_percent", scrollPercent.coerceIn(0, 100))
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict(
            TABLE_BOOKMARKS,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun deleteBookmark(url: String) {
        writableDatabase.delete(TABLE_BOOKMARKS, "url = ?", arrayOf(url))
    }

    fun getBookmarks(): List<BookmarkEntry> {
        val list = mutableListOf<BookmarkEntry>()
        readableDatabase.rawQuery(
            "SELECT id, url, title, scroll_percent, created_at FROM $TABLE_BOOKMARKS ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    BookmarkEntry(
                        id = c.getLong(0),
                        url = c.getString(1),
                        title = c.getString(2),
                        scrollPercent = c.getInt(3),
                        createdAt = c.getLong(4)
                    )
                )
            }
        }
        return list
    }

    /** [catalogTitle] is the book's title from search results, which replaces a stored one. */
    fun recordHistory(url: String, title: String, scrollPercent: Int = 0, catalogTitle: String = "") =
        Perf.time("record history (UI)") {
            writeHistory(url, title, scrollPercent)
            if (catalogTitle.isNotBlank()) {
                updateHistoryTitleByKey(ReaderSessionController.extractBookKey(url.substringBefore("#")), catalogTitle)
            }
        }

    private fun writeHistory(url: String, title: String, scrollPercent: Int) {
        if (url.isBlank() || url.startsWith("about:") || url.startsWith("data:")) return
        if (title.equals("Webpage not available", ignoreCase = true)) return
        val cleanUrl = url.substringBefore("#")
        // History keeps only book entries (one latest entry per book).
        if (!ReaderSessionController.isBookEntryUrl(cleanUrl)) return

        val bookKey = ReaderSessionController.extractBookKey(cleanUrl)
        val existingPercent = getScrollProgress(cleanUrl)
        val mergedPercent = if (scrollPercent > 0) scrollPercent else existingPercent

        val db = writableDatabase
        db.beginTransaction()
        try {
            var preservedTitle = ""
            if (bookKey.isNotBlank()) {
                db.rawQuery(
                    "SELECT title FROM $TABLE_HISTORY WHERE LOWER(url) LIKE ? ORDER BY last_visited_at DESC LIMIT 1",
                    arrayOf("%$bookKey%")
                ).use { c ->
                    if (c.moveToFirst()) {
                        preservedTitle = c.getString(0).orEmpty()
                    }
                }
                // Remove older duplicate entries for the same book.
                db.delete(
                    TABLE_HISTORY,
                    "LOWER(url) LIKE ? AND url != ?",
                    arrayOf("%$bookKey%", cleanUrl)
                )
            }
            val bestTitle = ReaderSessionController.pickHistoryTitle(preservedTitle, title, cleanUrl)
            val values = ContentValues().apply {
                put("url", cleanUrl)
                put("title", bestTitle.ifBlank { cleanUrl })
                put("scroll_percent", mergedPercent.coerceIn(0, 100))
                put("last_visited_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict(
                TABLE_HISTORY,
                null,
                values,
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        trimHistory()
    }

    /** Like [updateBookTitleByKey], but leaves bookmark names alone. */
    fun updateHistoryTitleByKey(bookKey: String, fullTitle: String) {
        val cleanKey = bookKey.trim().lowercase()
        val cleanTitle = fullTitle.trim()
        if (cleanKey.isBlank() || cleanTitle.isBlank()) return
        val values = ContentValues().apply { put("title", cleanTitle) }
        writableDatabase.update(TABLE_HISTORY, values, "LOWER(url) LIKE ?", arrayOf("%$cleanKey%"))
    }

    /** Renames this book's bookmarks that are only named after the URL slug. */
    fun updateSlugBookmarkTitles(bookKey: String, slugTitle: String, fullTitle: String) {
        val cleanKey = bookKey.trim().lowercase()
        if (cleanKey.isBlank() || slugTitle.isBlank() || fullTitle.isBlank()) return
        val values = ContentValues().apply { put("title", fullTitle.trim()) }
        writableDatabase.update(
            TABLE_BOOKMARKS,
            values,
            "LOWER(url) LIKE ? AND LOWER(title) = ?",
            arrayOf("%$cleanKey%", slugTitle.lowercase())
        )
    }

    /**
     * Deletes non-book entries and removes older duplicate rows for the same book,
     * keeping only the most recently visited entry per book.
     */
    fun pruneHistoryToUniqueBooks() {
        val all = getHistory()
        val seenBooks = mutableSetOf<String>()
        val urlsToDelete = mutableListOf<String>()
        for (entry in all) {
            if (!ReaderSessionController.isBookEntryUrl(entry.url)) {
                // Videos and courses saved by older versions are hidden, not erased.
                if ("/videos/" in entry.url || "/course/" in entry.url) continue
                urlsToDelete.add(entry.url)
                continue
            }
            val bookKey = ReaderSessionController.extractBookKey(entry.url)
            if (!seenBooks.add(bookKey)) {
                urlsToDelete.add(entry.url)
            }
        }
        if (urlsToDelete.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (u in urlsToDelete) {
                db.delete(TABLE_HISTORY, "url = ?", arrayOf(u))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Computes whole-book progress using persisted book_toc if available,
     * otherwise falls back to the stored chapter scroll percent.
     */
    fun getOverallBookProgress(url: String, chapterPercent: Int): Int {
        val bookKey = ReaderSessionController.extractBookKey(url)
        val rawToc = getBookToc(bookKey) ?: return chapterPercent.coerceIn(0, 100)
        return runCatching {
            val obj = JSONObject(rawToc)
            val arr = obj.optJSONArray("items") ?: return chapterPercent.coerceIn(0, 100)
            val chapters = mutableListOf<BookChapterMeta>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val depth = item.optInt("depth", 0).coerceAtLeast(0)
                val file = item.optString("file").lowercase()
                val itemUrl = item.optString("url")
                if (file.isNotBlank() && itemUrl.isNotBlank()) {
                    chapters.add(
                        BookChapterMeta(
                            url = itemUrl,
                            file = file,
                            title = item.optString("title"),
                            duration = item.optInt("duration", 0).coerceAtLeast(0),
                            depth = depth
                        )
                    )
                }
            }
            ReaderSessionController.computeOverallBookProgress(
                chapterUrl = url,
                chapterPercent = chapterPercent,
                bookTocBookKey = obj.optString("bookKey", bookKey),
                bookChapters = chapters
            ) ?: chapterPercent.coerceIn(0, 100)
        }.getOrElse { chapterPercent.coerceIn(0, 100) }
    }

    fun updateScrollProgress(url: String, scrollPercent: Int) {
        if (url.isBlank()) return
        val cleanUrl = url.substringBefore("#")
        val clamped = scrollPercent.coerceIn(0, 100)
        val values = ContentValues().apply {
            put("scroll_percent", clamped)
            put("last_visited_at", System.currentTimeMillis())
        }
        val bmValues = ContentValues().apply { put("scroll_percent", clamped) }
        Perf.time("save progress (UI)") {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.update(TABLE_HISTORY, values, "url = ?", arrayOf(cleanUrl))
                db.update(TABLE_BOOKMARKS, bmValues, "url = ?", arrayOf(cleanUrl))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getScrollProgress(url: String): Int {
        val cleanUrl = url.substringBefore("#")
        readableDatabase.rawQuery(
            "SELECT scroll_percent FROM $TABLE_HISTORY WHERE url = ? LIMIT 1",
            arrayOf(cleanUrl)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /**
     * Saved chapter position to reopen [url] at: its history row, or its bookmark when history
     * has no row (for example after the book was deleted from history).
     */
    fun getRestorePercent(url: String): Int {
        val cleanUrl = url.substringBefore("#")
        for (table in listOf(TABLE_HISTORY, TABLE_BOOKMARKS)) {
            readableDatabase.rawQuery(
                "SELECT scroll_percent FROM $table WHERE url = ? LIMIT 1",
                arrayOf(cleanUrl)
            ).use { c ->
                if (c.moveToFirst()) return c.getInt(0)
            }
        }
        // Saved under another library's address or book slug.
        val chapter = ReaderSessionController.canonicalChapterKey(cleanUrl)
        for (table in listOf(TABLE_HISTORY, TABLE_BOOKMARKS)) {
            readableDatabase.rawQuery("SELECT url, scroll_percent FROM $table", null).use { c ->
                while (c.moveToNext()) {
                    if (ReaderSessionController.canonicalChapterKey(c.getString(0)) == chapter) return c.getInt(1)
                }
            }
        }
        return 0
    }

    /** Removes every history entry for the book containing [url]. Bookmarks are kept. */
    fun deleteHistoryForBook(url: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stored = mutableListOf<String>()
            db.rawQuery("SELECT url FROM $TABLE_HISTORY", null).use { c ->
                while (c.moveToNext()) stored.add(c.getString(0))
            }
            ReaderSessionController.historyUrlsForBook(stored, url).forEach {
                db.delete(TABLE_HISTORY, "url = ?", arrayOf(it))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getHistory(): List<HistoryEntry> {
        val list = mutableListOf<HistoryEntry>()
        readableDatabase.rawQuery(
            "SELECT url, title, scroll_percent, last_visited_at FROM $TABLE_HISTORY ORDER BY last_visited_at DESC LIMIT 200",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    HistoryEntry(
                        url = c.getString(0),
                        title = c.getString(1),
                        scrollPercent = c.getInt(2),
                        lastVisitedAt = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    fun clearHistory() {
        writableDatabase.delete(TABLE_HISTORY, null, null)
    }

    private fun trimHistory() {
        writableDatabase.execSQL(
            """
            DELETE FROM $TABLE_HISTORY
            WHERE url NOT IN (
                SELECT url FROM $TABLE_HISTORY
                ORDER BY last_visited_at DESC
                LIMIT 200
            )
            """.trimIndent()
        )
    }

    companion object {
        private const val DB_NAME = "oreilly_reader.db"
        private const val DB_VERSION = 5
        private const val TABLE_BOOKMARKS = "bookmarks"
        private const val TABLE_HISTORY = "history"
        private const val TABLE_BOOK_TOC = "book_toc"
    }
}
