package app.libraryproxyreader.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.ImageView
import android.widget.LinearLayout
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Byte-capped in-memory image loader for native reader chapters.
 * Supports HTTP(S) figures (with CookieManager cookies, Referer, and browser User-Agent
 * so O'Reilly / EZproxy / OpenAthens / CDN assets load at full quality) and data:image URIs.
 */
object ReaderImageLoader {

    private const val TAG = "ReaderImageLoader"
    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024 // 16 MB
    private const val FAILURE_COOLDOWN_MS = 30_000L
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val failedAtMs = mutableMapOf<String, Long>()
    private val executor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun load(imageView: ImageView, imageUrl: String, refererUrl: String = "") {
        imageView.tag = imageUrl
        if (imageUrl.isBlank()) {
            imageView.visibility = View.GONE
            return
        }

        val cached = cache.get(imageUrl)
        if (cached != null) {
            applyBitmap(imageView, cached)
            return
        }

        synchronized(failedAtMs) {
            val ts = failedAtMs[imageUrl]
            if (ts != null && System.currentTimeMillis() - ts < FAILURE_COOLDOWN_MS) {
                imageView.visibility = View.GONE
                return
            }
        }

        imageView.setImageDrawable(null)
        imageView.visibility = View.VISIBLE

        executor.execute {
            val bitmap = if (imageUrl.startsWith("data:image/", ignoreCase = true)) {
                decodeDataUri(imageUrl)
            } else {
                fetchBitmap(imageUrl, refererUrl)
            }
            if (bitmap != null) {
                synchronized(failedAtMs) { failedAtMs.remove(imageUrl) }
                cache.put(imageUrl, bitmap)
                mainHandler.post {
                    if (imageView.tag == imageUrl) {
                        applyBitmap(imageView, bitmap)
                    }
                }
            } else {
                synchronized(failedAtMs) { failedAtMs[imageUrl] = System.currentTimeMillis() }
                mainHandler.post {
                    if (imageView.tag == imageUrl) {
                        imageView.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun applyBitmap(imageView: ImageView, bitmap: Bitmap) {
        imageView.visibility = View.VISIBLE
        val lp = imageView.layoutParams
        val density = imageView.resources.displayMetrics.density
        val maxContentWidth = imageView.resources.displayMetrics.widthPixels - (32 * density).toInt()
        // Prevent tiny icons/inline figures from being stretched to full screen width (which looks blurry).
        val naturalMaxUpscaled = (bitmap.width * density * 0.75f).toInt().coerceAtLeast(bitmap.width)
        val shouldWrap = bitmap.width in 1..(maxContentWidth / 2) && naturalMaxUpscaled < maxContentWidth
        if (lp is LinearLayout.LayoutParams) {
            val targetW = if (shouldWrap) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            val targetGravity = if (shouldWrap) Gravity.CENTER_HORIZONTAL else Gravity.NO_GRAVITY
            if (lp.width != targetW || lp.gravity != targetGravity) {
                lp.width = targetW
                lp.gravity = targetGravity
                imageView.layoutParams = lp
            }
        }
        imageView.setImageBitmap(bitmap)
    }

    fun trimMemory() {
        cache.evictAll()
    }

    fun clearFailures() {
        synchronized(failedAtMs) { failedAtMs.clear() }
    }

    private fun decodeDataUri(dataUri: String): Bitmap? {
        return runCatching {
            val comma = dataUri.indexOf(',')
            if (comma < 0) return null
            val meta = dataUri.substring(0, comma)
            val payload = dataUri.substring(comma + 1)
            if (!meta.contains(";base64", ignoreCase = true)) return null
            val bytes = Base64.decode(payload, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.onFailure {
            Log.w(TAG, "Failed to decode data URI image", it)
        }.getOrNull()
    }

    private fun fetchBitmap(urlStr: String, refererUrl: String): Bitmap? {
        return runCatching {
            val host = Uri.parse(urlStr).host?.lowercase().orEmpty()
            val refererHost = Uri.parse(refererUrl).host?.lowercase().orEmpty()
            val sendCookies = host.isNotBlank() && (
                host.contains("oreilly") ||
                    host.contains("ezproxy") ||
                    (refererHost.isNotBlank() && host == refererHost)
                )
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 12000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", BROWSER_UA)
                setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
                if (refererUrl.startsWith("http://", true) || refererUrl.startsWith("https://", true)) {
                    setRequestProperty("Referer", refererUrl)
                }
                if (sendCookies) {
                    val cookie = runCatching { CookieManager.getInstance().getCookie(urlStr) }.getOrNull()
                    if (!cookie.isNullOrBlank()) {
                        setRequestProperty("Cookie", cookie)
                    }
                }
            }
            try {
                val code = conn.responseCode
                val contentType = conn.contentType.orEmpty().lowercase()
                if (code in 200..299 && !contentType.startsWith("text/html")) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp == null) {
                        Log.w(TAG, "Decode returned null ($contentType, ${bytes.size} bytes) for $urlStr")
                    }
                    bmp
                } else {
                    Log.w(TAG, "HTTP $code ($contentType) for $urlStr")
                    null
                }
            } finally {
                conn.disconnect()
            }
        }.onFailure {
            Log.w(TAG, "Fetch failed for $urlStr: ${it.message}")
        }.getOrNull()
    }
}
