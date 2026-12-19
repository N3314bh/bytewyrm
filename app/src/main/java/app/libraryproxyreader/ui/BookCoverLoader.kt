package app.libraryproxyreader.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import app.libraryproxyreader.R
import app.libraryproxyreader.reader.ReaderSessionController
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Lightweight in-memory cover thumbnail loader with zero external dependencies.
 * Fetches public cover images by ISBN (no library cookies sent) and caches them in RAM.
 */
object BookCoverLoader {

    private val cache = object : LruCache<String, Bitmap>(48) {}
    private val failed = mutableSetOf<String>()
    private val executor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun load(imageView: ImageView, bookUrl: String, explicitCoverUrl: String = "") {
        val isbnCoverUrl = ReaderSessionController.buildCoverUrl(bookUrl)
        val fallbackUrl = explicitCoverUrl.trim().takeIf {
            (it.startsWith("https://", true) || it.startsWith("http://", true)) &&
                !it.contains("ezproxy", true)
        }.orEmpty()
        val coverUrl = isbnCoverUrl.ifBlank { fallbackUrl }
        imageView.tag = coverUrl
        if (coverUrl.isBlank()) {
            imageView.setImageResource(R.drawable.ic_book_placeholder)
            imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
            return
        }

        val cached = cache.get(coverUrl)
        if (cached != null) {
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setImageBitmap(cached)
            return
        }

        imageView.setImageResource(R.drawable.ic_book_placeholder)
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE

        synchronized(failed) {
            if (failed.contains(coverUrl)) return
        }

        executor.execute {
            val bitmap = fetchBitmap(coverUrl)
            if (bitmap != null) {
                cache.put(coverUrl, bitmap)
                mainHandler.post {
                    if (imageView.tag == coverUrl) {
                        imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                        imageView.setImageBitmap(bitmap)
                    }
                }
            } else {
                synchronized(failed) { failed.add(coverUrl) }
            }
        }
    }

    fun trimMemory() {
        cache.evictAll()
    }

    private fun fetchBitmap(urlStr: String): Bitmap? {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.use { BitmapFactory.decodeStream(it) }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}
