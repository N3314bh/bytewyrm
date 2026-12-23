package app.libraryproxyreader.reader

/**
 * Tracks the one in-flight table-of-contents request. The request runs inside the engine
 * WebView's current page, so navigating that WebView aborts it: while [isPending], background
 * loads must wait.
 */
class TocFetchGate(
    private val maxAttempts: Int = 3,
    private val maxGiveUps: Int = 2
) {
    private val giveUps = HashMap<String, Int>()

    var pendingBookKey: String? = null
        private set

    private var attempts = 0

    val isPending: Boolean get() = pendingBookKey != null

    /**
     * Starts tracking a request for [bookKey]; false if one is already pending for it, or if
     * it has been given up on too often to keep retrying unless [userRequested].
     */
    fun begin(bookKey: String, userRequested: Boolean = false): Boolean {
        if (pendingBookKey == bookKey) return false
        if (!userRequested && (giveUps[bookKey] ?: 0) >= maxGiveUps) return false
        pendingBookKey = bookKey
        attempts = 1
        return true
    }

    /** Every attempt for the pending book failed. */
    fun giveUp() {
        pendingBookKey?.let { giveUps[it] = (giveUps[it] ?: 0) + 1 }
        reset()
    }

    /** The request for [bookKey] failed; true if it should be tried again. */
    fun retryAfterFailure(bookKey: String): Boolean {
        if (pendingBookKey != bookKey || attempts >= maxAttempts) return false
        attempts++
        return true
    }

    fun reset() {
        pendingBookKey = null
        attempts = 0
    }
}
