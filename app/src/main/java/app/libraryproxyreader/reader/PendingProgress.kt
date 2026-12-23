package app.libraryproxyreader.reader

/**
 * The latest scroll position not yet written to the database. The URL and percent are captured
 * together, so a later write can't pair one chapter's percent with another chapter.
 */
class PendingProgress {

    private var pending: Pair<String, Int>? = null

    /** Records a position; true if nothing was waiting, so a write needs scheduling. */
    fun record(url: String, percent: Int): Boolean {
        if (url.isBlank()) return false
        val wasEmpty = pending == null
        pending = url to percent
        return wasEmpty
    }

    /** Returns and clears the waiting position. */
    fun take(): Pair<String, Int>? = pending.also { pending = null }
}
