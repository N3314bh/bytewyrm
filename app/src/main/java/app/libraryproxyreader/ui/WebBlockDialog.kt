package app.libraryproxyreader.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.R
import app.libraryproxyreader.reader.ReaderBlock
import app.libraryproxyreader.reader.ReaderPalette

/**
 * Lightweight, disposable on-demand WebView modal for complex HTML blocks
 * (tables, SVGs, MathML). Created when tapped and destroyed immediately on dismiss
 * so zero Chromium rendering RAM stays allocated during normal reading.
 */
object WebBlockDialog {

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

        val doc = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8"/>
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
              ${block.rawHtml}
            </body>
            </html>
        """.trimIndent()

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

    private fun colorToHex(color: Int): String =
        String.format("#%06X", 0xFFFFFF and color)

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
