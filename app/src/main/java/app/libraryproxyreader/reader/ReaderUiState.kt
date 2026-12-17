package app.libraryproxyreader.reader

/**
 * Immutable derived UI state for the reader's navigation bar, TOC sheet, and progress bar.
 * Computing all of these from one place prevents drift between Prev/Next buttons,
 * TOC highlighting, loading states, and library proxy origins.
 */
data class ReaderNavState(
    val currentUrl: String,
    val prevUrl: String,
    val nextUrl: String,
    val canPrev: Boolean,
    val canNext: Boolean,
    val activeTocIndex: Int,
    val tocSubtitle: String,
    val showNavBar: Boolean,
    val isLoading: Boolean
)

object ReaderUiStateDeriver {

    fun deriveNavState(
        currentUrl: String,
        chapterToc: List<TocEntry>,
        domPrevUrl: String,
        domNextUrl: String,
        activeOrigin: String,
        isLoading: Boolean,
        chromeVisible: Boolean,
        isFullscreen: Boolean,
        inReaderMode: Boolean
    ): ReaderNavState {
        val currentCanonical = ReaderSessionController.canonicalChapterKey(currentUrl)

        fun resolveAdjacent(domCandidate: String, delta: Int): String {
            val fromDom = domCandidate.takeIf {
                it.isNotBlank() && ReaderSessionController.canonicalChapterKey(it) != currentCanonical
            }
            val raw = fromDom ?: ReaderSessionController.findAdjacentTocUrl(currentUrl, delta, chapterToc)
            if (raw.isBlank()) return ""
            val rewritten = if (activeOrigin.isNotBlank()) {
                ReaderSessionController.rewriteToActiveOrigin(raw, activeOrigin)
            } else {
                raw
            }
            return rewritten.takeIf {
                ReaderSessionController.canonicalChapterKey(it) != currentCanonical
            }.orEmpty()
        }

        val resolvedPrev = resolveAdjacent(domPrevUrl, -1)
        val resolvedNext = resolveAdjacent(domNextUrl, +1)
        val activeTocIndex = ReaderSessionController.findCurrentTocIndex(currentUrl, chapterToc)

        val totalTopLevel = chapterToc.count { it.depth == 0 }.takeIf { it > 0 } ?: chapterToc.size
        val activeTopLevelIdx = if (activeTocIndex >= 0 && activeTocIndex in chapterToc.indices) {
            var topIdx = -1
            for (i in 0..activeTocIndex) {
                if (chapterToc[i].depth == 0) topIdx++
            }
            topIdx
        } else {
            -1
        }
        val tocSubtitle = if (activeTopLevelIdx >= 0) {
            "Section ${activeTopLevelIdx + 1} of $totalTopLevel"
        } else {
            "$totalTopLevel sections"
        }

        return ReaderNavState(
            currentUrl = currentUrl,
            prevUrl = resolvedPrev,
            nextUrl = resolvedNext,
            canPrev = !isLoading && resolvedPrev.isNotBlank(),
            canNext = !isLoading && resolvedNext.isNotBlank(),
            activeTocIndex = activeTocIndex,
            tocSubtitle = tocSubtitle,
            showNavBar = inReaderMode && !isFullscreen && chromeVisible,
            isLoading = isLoading
        )
    }
}
