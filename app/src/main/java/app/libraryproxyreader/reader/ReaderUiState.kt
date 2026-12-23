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
        inReaderMode: Boolean,
        hasOfficialToc: Boolean = false
    ): ReaderNavState {
        val resolvedPrev = ReaderSessionController.resolveAdjacentChapterUrl(
            currentUrl = currentUrl,
            delta = -1,
            toc = chapterToc,
            domCandidate = domPrevUrl,
            hasOfficialToc = hasOfficialToc,
            activeOrigin = activeOrigin
        )
        val resolvedNext = ReaderSessionController.resolveAdjacentChapterUrl(
            currentUrl = currentUrl,
            delta = +1,
            toc = chapterToc,
            domCandidate = domNextUrl,
            hasOfficialToc = hasOfficialToc,
            activeOrigin = activeOrigin
        )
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
