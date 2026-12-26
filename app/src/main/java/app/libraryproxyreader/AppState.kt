package app.libraryproxyreader

/** Which top-level surface MainActivity is showing. */
enum class UiMode {
    /** Native library home (Continue Reading, bookmarks). */
    HOME,

    /** Native search results. */
    SEARCH,

    /** Native book page with details and Start / Resume. */
    DETAILS,

    /** Native chapter reader backed by the hidden engine WebView. */
    READER,

    /** The engine WebView is visible so the user can sign in to their library portal / SSO / CAPTCHA. */
    AUTH
}

/**
 * Mutable state shared between MainActivity and its controllers: the visible mode and
 * the page the user is currently reading. Only [MainActivity.setUiMode] changes [uiMode].
 */
class AppState {
    var uiMode: UiMode = UiMode.HOME
    var currentUrl: String = ""
    var currentTitle: String = ""
    var currentScrollPercent: Int = 0

    /** Last URL whose scroll position was restored in the AUTH-mode WebView, so it is restored only once. */
    var lastRestoredUrl: String = ""
}
