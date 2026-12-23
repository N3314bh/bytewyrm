package app.libraryproxyreader.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.libraryproxyreader.reader.CachedChapter
import app.libraryproxyreader.reader.ReaderSessionController
import org.json.JSONObject

data class CapturedAncestor(
    val tag: String,
    val id: String,
    val cls: String
)

data class CapturedStyleSheet(
    val isLink: Boolean,
    val content: String, // cssText for inline, href for link
    val media: String = ""
)

data class CapturedPageStyle(
    val url: String,
    val sheets: List<CapturedStyleSheet>,
    val readableCount: Int,
    val blockedCount: Int,
    val waitMs: Long,
    val cssBytes: Int,
    val contentFound: Boolean,
    val timedOut: Boolean,
    val rootFontSize: String,
    val contentId: String,
    val contentClass: String,
    val htmlClass: String,
    val bodyClass: String,
    val ancestors: List<CapturedAncestor>
) {
    companion object {
        fun parse(rawJson: String): CapturedPageStyle {
            val obj = JSONObject(rawJson)
            val sheets = mutableListOf<CapturedStyleSheet>()
            obj.optJSONArray("sheets")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val kind = item.optString("kind")
                    val media = item.optString("media")
                    if (kind == "link") {
                        val href = item.optString("href")
                        if (href.isNotBlank()) {
                            sheets.add(CapturedStyleSheet(isLink = true, content = href, media = media))
                        }
                    } else {
                        val css = item.optString("css")
                        if (css.isNotBlank()) {
                            sheets.add(CapturedStyleSheet(isLink = false, content = css, media = media))
                        }
                    }
                }
            }
            val ancestors = mutableListOf<CapturedAncestor>()
            obj.optJSONArray("ancestors")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val tag = item.optString("tag").lowercase()
                    if (tag.isNotBlank()) {
                        ancestors.add(
                            CapturedAncestor(
                                tag = tag,
                                id = item.optString("id"),
                                cls = item.optString("cls")
                            )
                        )
                    }
                }
            }
            return CapturedPageStyle(
                url = obj.optString("url"),
                sheets = sheets,
                readableCount = obj.optInt("readableCount", 0),
                blockedCount = obj.optInt("blockedCount", 0),
                waitMs = obj.optLong("waitMs", 0L),
                cssBytes = obj.optInt("cssBytes", 0),
                contentFound = obj.optBoolean("contentFound", false),
                timedOut = obj.optBoolean("timedOut", false),
                rootFontSize = obj.optString("rootFontSize"),
                contentId = obj.optString("contentId"),
                contentClass = obj.optString("contentClass"),
                htmlClass = obj.optString("htmlClass"),
                bodyClass = obj.optString("bodyClass"),
                ancestors = ancestors
            )
        }
    }
}

/**
 * Debug-only Milestone 1 prototype: displays the current cached chapter in a disposable,
 * JS-disabled full-screen WebView with captured publisher CSS and a strict CSP.
 */
object OriginalLayoutDialog {

    private val DANGEROUS_TAG_REGEX = Regex(
        """<(script|meta|base|form|iframe|object|embed)\b[^>]*>[\s\S]*?</\1>|<(script|meta|base|form|iframe|object|embed)\b[^>]*/?>""",
        RegexOption.IGNORE_CASE
    )
    private val SAFE_TAG_REGEX = Regex("^[a-z][a-z0-9-]*$")
    private val SAFE_CSS_SIZE_REGEX = Regex("""^[0-9.]+(?:px|em|rem|%)$""")

    fun show(context: Context, chapter: CachedChapter, style: CapturedPageStyle?) {
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F5F5F5"))
            val padH = dp(context, 12)
            val padV = dp(context, 8)
            setPadding(padH, padV, padH, padV)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleView = TextView(context).apply {
            text = chapter.title.ifBlank { "Original layout" }
            textSize = 14f
            setTextColor(Color.BLACK)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val statsText = if (style != null) {
            val kb = style.cssBytes / 1024
            val src = ReaderSessionController.extractFileName(style.url).ifBlank { "?" }
            val timeoutTag = if (style.timedOut) " timeout" else ""
            "CSS[$src]: ${style.readableCount} ok, ${style.blockedCount} linked, ${kb}KB, ${style.waitMs}ms$timeoutTag"
        } else {
            "CSS: not captured yet (reload chapter first)"
        }
        val statsView = TextView(context).apply {
            text = statsText
            textSize = 11f
            setTextColor(Color.DKGRAY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleView)
        titleCol.addView(statsView)

        val closeBtn = Button(context).apply {
            text = "Close"
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(titleCol)
        header.addView(closeBtn)

        var renderProcessGone = false
        val webView = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.WHITE)
            settings.apply {
                javaScriptEnabled = false
                domStorageEnabled = false
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                useWideViewPort = true
                loadWithOverviewMode = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val reqUrl = request?.url?.toString().orEmpty()
                    val baseChapter = ReaderSessionController.normalizeCacheKey(chapter.url)
                    val sameDocFragment = reqUrl.startsWith("#") ||
                        (reqUrl.contains("#") && ReaderSessionController.normalizeCacheKey(reqUrl) == baseChapter)
                    // Keep the dialog strictly inside the static document + CSP.
                    return !sameDocFragment
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    renderProcessGone = true
                    dialog.dismiss()
                    return true
                }
            }
        }

        val doc = buildDocument(chapter, style)
        webView.loadDataWithBaseURL(chapter.url, doc, "text/html", "UTF-8", null)

        root.addView(header)
        root.addView(webView)
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            if (!renderProcessGone) {
                webView.stopLoading()
                webView.loadUrl("about:blank")
            }
            webView.destroy()
        }
        dialog.show()
    }

    internal fun buildDocument(chapter: CachedChapter, style: CapturedPageStyle?): String {
        val sanitizedBody = sanitizeHtml(chapter.html)
        val stylesHtml = style?.sheets.orEmpty().joinToString("\n") { sheet ->
            if (sheet.isLink) {
                val mediaAttr = sheet.media.takeIf { it.isNotBlank() }?.let { " media=\"${escapeAttr(it)}\"" }.orEmpty()
                "<link rel=\"stylesheet\" href=\"${escapeAttr(sheet.content)}\"$mediaAttr/>"
            } else {
                val safeCss = sheet.content.replace("</style", "<\\/style", ignoreCase = true)
                val mediaAttr = sheet.media.takeIf { it.isNotBlank() }?.let { " media=\"${escapeAttr(it)}\"" }.orEmpty()
                "<style$mediaAttr>\n$safeCss\n</style>"
            }
        }
        val rootFsRule = style?.rootFontSize
            ?.takeIf { SAFE_CSS_SIZE_REGEX.matches(it) }
            ?.let { "html { font-size: $it; }" }
            .orEmpty()

        val htmlClass = style?.htmlClass?.takeIf { it.isNotBlank() }?.let { " class=\"${escapeAttr(it)}\"" }.orEmpty()
        val bodyClass = style?.bodyClass?.takeIf { it.isNotBlank() }?.let { " class=\"${escapeAttr(it)}\"" }.orEmpty()

        val contentIdAttr = (style?.contentId?.takeIf { it.isNotBlank() } ?: "sbo-rt-content")
            .let { " id=\"${escapeAttr(it)}\"" }
        val contentClassAttr = style?.contentClass?.takeIf { it.isNotBlank() }
            ?.let { " class=\"${escapeAttr(it)}\"" }
            .orEmpty()

        val openWrappers = StringBuilder()
        val closeWrappers = StringBuilder()
        style?.ancestors.orEmpty().forEach { anc ->
            if (SAFE_TAG_REGEX.matches(anc.tag)) {
                val idAttr = anc.id.takeIf { it.isNotBlank() }?.let { " id=\"${escapeAttr(it)}\"" }.orEmpty()
                val clsAttr = anc.cls.takeIf { it.isNotBlank() }?.let { " class=\"${escapeAttr(it)}\"" }.orEmpty()
                openWrappers.append("<${anc.tag}$idAttr$clsAttr>")
                closeWrappers.insert(0, "</${anc.tag}>")
            }
        }

        return """
            <!doctype html>
            <html$htmlClass>
            <head>
              <meta charset="utf-8"/>
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes"/>
              <meta http-equiv="Content-Security-Policy" content="default-src 'none'; form-action 'none'; base-uri 'none'; img-src https: data:; style-src 'unsafe-inline' https:; font-src https: data:;"/>
              <style>
                $rootFsRule
                :where(html, body) {
                  margin: 0;
                  padding: 0;
                  background: #fff;
                  color: #111;
                }
                :where(body) {
                  padding: 12px 16px 48px;
                }
                :where(img, svg) {
                  max-width: 100%;
                  height: auto;
                }
              </style>
              $stylesHtml
            </head>
            <body$bodyClass>
              $openWrappers
              <div$contentIdAttr$contentClassAttr>
                $sanitizedBody
              </div>
              $closeWrappers
            </body>
            </html>
        """.trimIndent()
    }

    /**
     * Removes dangerous element tags only. Event-handler attributes and javascript: URLs are
     * already stripped in the DOM by buildExtractChapterScript, and this WebView runs with
     * JavaScript disabled + default-src 'none' CSP so regexes must NOT run over prose/code text.
     */
    internal fun sanitizeHtml(html: String): String = html.replace(DANGEROUS_TAG_REGEX, "")

    internal fun escapeAttr(value: String): String = value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
