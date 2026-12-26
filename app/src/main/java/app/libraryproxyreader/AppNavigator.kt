package app.libraryproxyreader

import app.libraryproxyreader.reader.BookPreview

/**
 * Callbacks the controllers use to reach app-level navigation owned by [MainActivity].
 * Keeps controllers independent of the activity class itself.
 */
interface AppNavigator {
    /**
     * Central URL router: auth gate, book page for book overviews, native reader for chapters,
     * engine WebView for portal pages.
     */
    fun openUrl(url: String)

    /** Like [openUrl], but goes straight to reading, also for a book overview. */
    fun readUrl(url: String)

    /** Shows the book page of the book that [url] belongs to. */
    fun openBook(url: String, preview: BookPreview = BookPreview())

    /** Opens a non-O'Reilly link in a Custom Tab (falling back to an external browser). */
    fun openExternalUrl(url: String)

    fun showLibraryHome()
    fun setUiMode(mode: UiMode)

    fun openSettings()
    fun openBookmarks()
    fun openHistory()

    fun applyReaderStyles()
    fun updateBookmarkIcon()
    fun refreshLibraryHomeIfShowing()
}
