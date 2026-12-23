package app.libraryproxyreader.web

import android.webkit.JavascriptInterface

class ReaderBridge(
    private val onScrollProgressChanged: (url: String, percent: Int) -> Unit,
    private val onSessionMaybeExpired: () -> Unit,
    private val onActionFeedback: (message: String) -> Unit,
    private val onAutoLoginStatus: (status: String) -> Unit,
    private val onChapterExtracted: (json: String) -> Unit = {},
    private val onChapterPrefetched: (json: String) -> Unit = {},
    private val onSearchResults: (json: String) -> Unit = {},
    private val onReaderLinkClicked: (url: String) -> Unit = {},
    private val onRequestNextChapter: (afterUrl: String) -> Unit = {},
    private val onRequestPrevChapter: (beforeUrl: String) -> Unit = {},
    private val onActiveChapterChanged: (url: String, title: String, percent: Int) -> Unit = { _, _, _ -> },
    private val onBookTocFetched: (json: String) -> Unit = {},
    private val onBookTocFailed: (bookKey: String) -> Unit = {},
    private val onBookStartUrl: (url: String, pageUrl: String) -> Unit = { _, _ -> },
    private val onBookTitleResolved: (bookKey: String, title: String) -> Unit = { _, _ -> },
    private val onPageStylesCaptured: (json: String) -> Unit = {},
    private val onChapterFetched: (json: String) -> Unit = {}
) {
    @JavascriptInterface
    fun reportScroll(url: String, percent: Int) {
        onScrollProgressChanged(url, percent.coerceIn(0, 100))
    }

    @JavascriptInterface
    fun reportSessionExpired() {
        onSessionMaybeExpired()
    }

    @JavascriptInterface
    fun reportFeedback(message: String) {
        onActionFeedback(message)
    }

    @JavascriptInterface
    fun reportAutoLoginStatus(status: String) {
        onAutoLoginStatus(status)
    }

    @JavascriptInterface
    fun reportChapterData(json: String) {
        onChapterExtracted(json)
    }

    @JavascriptInterface
    fun reportFetchedChapter(json: String) {
        onChapterFetched(json)
    }

    @JavascriptInterface
    fun reportPrefetchedChapter(json: String) {
        onChapterPrefetched(json)
    }

    @JavascriptInterface
    fun reportSearchResults(json: String) {
        onSearchResults(json)
    }

    @JavascriptInterface
    fun openLink(url: String) {
        onReaderLinkClicked(url)
    }

    @JavascriptInterface
    fun requestNextChapter(afterUrl: String) {
        onRequestNextChapter(afterUrl)
    }

    @JavascriptInterface
    fun requestPrevChapter(beforeUrl: String) {
        onRequestPrevChapter(beforeUrl)
    }

    @JavascriptInterface
    fun reportActiveChapter(url: String, title: String, percent: Int) {
        onActiveChapterChanged(url, title, percent.coerceIn(0, 100))
    }

    @JavascriptInterface
    fun reportBookToc(json: String) {
        onBookTocFetched(json)
    }

    @JavascriptInterface
    fun reportBookTocFailed(bookKey: String) {
        onBookTocFailed(bookKey)
    }

    @JavascriptInterface
    fun reportBookStartUrl(url: String, pageUrl: String) {
        onBookStartUrl(url, pageUrl)
    }

    @JavascriptInterface
    fun reportBookTitle(bookKey: String, title: String) {
        onBookTitleResolved(bookKey, title)
    }

    @JavascriptInterface
    fun reportPageStyles(json: String) {
        onPageStylesCaptured(json)
    }
}
