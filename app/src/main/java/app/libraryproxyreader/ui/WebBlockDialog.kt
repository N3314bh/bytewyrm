package app.libraryproxyreader.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.R
import app.libraryproxyreader.reader.ReaderBlock
import app.libraryproxyreader.reader.ReaderPalette
import app.libraryproxyreader.reader.TexMath
import java.io.ByteArrayInputStream
import java.util.UUID

/**
 * Lightweight, disposable on-demand WebView modal for complex HTML blocks
 * (tables, SVGs, MathML). Created when tapped and destroyed immediately on dismiss
 * so zero Chromium rendering RAM stays allocated during normal reading.
 */
object WebBlockDialog {

    /** Never reaches the network: the reserved ".invalid" host is served by [MathAssetClient]. */
    private const val MATH_ASSET_BASE = "https://bytewyrm.invalid/katex/"

    @SuppressLint("SetJavaScriptEnabled")
    fun show(context: Context, block: ReaderBlock.WebBlock, palette: ReaderPalette) {
        val bgHex = colorToHex(palette.background)
        val fgHex = colorToHex(palette.textPrimary)
        val borderHex = colorToHex(palette.divider)
        val codeBgHex = colorToHex(palette.codeBackground)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val hint = TextView(context).apply {
            text = "Pinch or scroll to inspect"
            textSize = 12f
            setTextColor(palette.textSecondary)
            val padH = dp(context, 16)
            val padV = dp(context, 8)
            setPadding(padH, padV, padH, padV)
        }

        val webView = WebView(context).apply {
            val heightPx = (context.resources.displayMetrics.heightPixels * 0.62f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                heightPx
            )
            setBackgroundColor(palette.background)
            settings.apply {
                javaScriptEnabled = false
                domStorageEnabled = false
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                loadWithOverviewMode = true
                useWideViewPort = true
                cacheMode = WebSettings.LOAD_DEFAULT
            }
        }

        val hasTex = TexMath.containsTex(block.rawHtml)
        if (hasTex) {
            // Only the bundled scripts can run: see the document's Content-Security-Policy.
            webView.settings.javaScriptEnabled = true
            webView.webViewClient = MathAssetClient(context.applicationContext)
        }
        val doc = buildDocument(
            block.rawHtml, bgHex, fgHex, borderHex, codeBgHex,
            mathHead = if (hasTex) buildMathHead(UUID.randomUUID().toString()) else ""
        )

        webView.loadDataWithBaseURL(block.chapterUrl, doc, "text/html", "UTF-8", null)
        container.addView(hint)
        container.addView(webView)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(block.kind.displayName)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            }
            .create()

        dialog.show()
    }

    internal fun buildDocument(
        bodyHtml: String,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        codeBgHex: String,
        mathHead: String = ""
    ): String = """
        <!doctype html>
        <html>
        <head>
          <meta charset="utf-8"/>
          $mathHead
          <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0, user-scalable=yes"/>
          <style>
            body {
              margin: 16px;
              background: $bgHex;
              color: $fgHex;
              font-family: -apple-system, Roboto, sans-serif;
              font-size: 14px;
              line-height: 1.5;
            }
            table {
              border-collapse: collapse;
              width: auto;
              min-width: 100%;
            }
            th, td {
              border: 1px solid $borderHex;
              padding: 8px 10px;
              text-align: left;
              vertical-align: top;
            }
            th {
              background: $codeBgHex;
              font-weight: 600;
            }
            body > img {
              max-width: 100%;
              height: auto;
              display: block;
              margin: 0 auto;
              padding: 8px;
              box-sizing: border-box;
              background: #fff;
            }
            svg {
              max-width: 100%;
              height: auto;
              display: block;
              margin: 0 auto;
            }
            math {
              font-size: 1.2em;
            }
            pre, code {
              font-family: monospace;
              background: $codeBgHex;
            }
          </style>
        </head>
        <body>
          $bodyHtml
        </body>
        </html>
    """.trimIndent()

    /** Loads KaTeX from the app's assets and lets nothing else in the document run. */
    internal fun buildMathHead(nonce: String, assetBase: String = MATH_ASSET_BASE): String =
        "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src * data:; " +
            "style-src 'unsafe-inline' $assetBase; font-src $assetBase; script-src 'nonce-$nonce'; " +
            "base-uri 'none'; form-action 'none'\"/>" +
            "<link rel=\"stylesheet\" href=\"${assetBase}katex.min.css\"/>" +
            "<script nonce=\"$nonce\" src=\"${assetBase}katex.min.js\"></script>" +
            "<script nonce=\"$nonce\" src=\"${assetBase}auto-render.min.js\"></script>" +
            "<script nonce=\"$nonce\">document.addEventListener('DOMContentLoaded', function() {" +
            "renderMathInElement(document.body, {throwOnError: false, delimiters: [" +
            "{left: '$$', right: '$$', display: true}," +
            "{left: '\\\\[', right: '\\\\]', display: true}," +
            "{left: '\\\\(', right: '\\\\)', display: false}]});});</script>"

    /** Serves [MATH_ASSET_BASE] from the app's assets, so formulas also render offline. */
    private class MathAssetClient(private val appContext: Context) : WebViewClient() {
        /** Links open in the browser, as without a client: no other page may load with scripts on. */
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return true
            if (uri.scheme == "https" || uri.scheme == "http") {
                runCatching {
                    appContext.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            return true
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val url = request?.url?.toString().orEmpty()
            if (!url.startsWith(MATH_ASSET_BASE)) return null
            val path = url.removePrefix(MATH_ASSET_BASE)
            val mime = when (path.substringAfterLast('.')) {
                "js" -> "text/javascript"
                "css" -> "text/css"
                "woff2" -> "font/woff2"
                else -> "application/octet-stream"
            }
            // The page has the book site's origin, and fonts from another one need this header.
            val headers = mapOf("Access-Control-Allow-Origin" to "*")
            return runCatching {
                WebResourceResponse(mime, "utf-8", 200, "OK", headers, appContext.assets.open("katex/$path"))
            }.getOrElse {
                WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, ByteArrayInputStream(ByteArray(0)))
            }
        }
    }

    private fun colorToHex(color: Int): String =
        String.format("#%06X", 0xFFFFFF and color)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
