package app.libraryproxyreader

/**
 * Callbacks the controllers use to reach app-level navigation owned by [MainActivity].
 * Keeps controllers independent of the activity class itself.
 */
interface AppNavigator {
    /** Central URL router: auth gate, native reader for chapters, engine WebView for portal pages. */
    fun openUrl(url: String)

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
