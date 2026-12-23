package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderSessionControllerTest {

    private val ddiaBase = "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/designing-data-intensive-applications/9781098119058/"
    private val homlBase = "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/hands-on-machine-learning/9781098125967/"

    @Test
    fun `extractBookKey normalizes both books and strips query and fragment`() {
        assertEquals(
            "/library/view/hands-on-machine-learning/9781098125967/",
            ReaderSessionController.extractBookKey("${homlBase}ch01.html?foo=1#sec2")
        )
        assertEquals(
            "/library/view/hands-on-machine-learning/9781098125967/",
            ReaderSessionController.extractBookKey(homlBase)
        )
    }

    @Test
    fun `isBookOverviewUrl detects landing pages but not chapters`() {
        assertTrue(ReaderSessionController.isBookOverviewUrl(homlBase))
        assertTrue(ReaderSessionController.isBookOverviewUrl(homlBase.trimEnd('/')))
        assertFalse(ReaderSessionController.isBookOverviewUrl("${homlBase}preface01.html"))
        assertFalse(ReaderSessionController.isBookOverviewUrl("${ddiaBase}ch13.html#top"))
    }

    @Test
    fun `prev button cache hit clears active request so late ch13 extraction cannot snap back`() {
        val controller = ReaderSessionController()
        // User requested ch12 from DISPLAY, served from cache -> cleared.
        controller.beginHiddenLoad(HiddenLoadPurpose.DISPLAY, "${ddiaBase}ch12.html")
        controller.clearActiveRequest()

        assertEquals(HiddenLoadPurpose.IDLE, controller.activePurpose)
        assertNull(controller.activeUrl)
        assertFalse(controller.shouldAcceptDisplayExtraction("${ddiaBase}ch13.html"))
    }

    @Test
    fun `display request rejects stale extraction from another book`() {
        val controller = ReaderSessionController()
        controller.beginHiddenLoad(HiddenLoadPurpose.DISPLAY, homlBase)

        assertFalse(controller.shouldAcceptDisplayExtraction("${ddiaBase}ch13.html"))
        assertFalse(controller.canAliasUnderRequestedKey("${ddiaBase}ch13.html"))
        assertTrue(controller.shouldAcceptDisplayExtraction("${homlBase}preface01.html"))
        assertTrue(controller.canAliasUnderRequestedKey("${homlBase}preface01.html"))
    }

    @Test
    fun `display request for specific chapter rejects wrong chapter from same book`() {
        val controller = ReaderSessionController()
        controller.beginHiddenLoad(HiddenLoadPurpose.DISPLAY, "${ddiaBase}ch12.html")

        assertFalse(controller.shouldAcceptDisplayExtraction("${ddiaBase}ch13.html"))
        assertTrue(controller.shouldAcceptDisplayExtraction("${ddiaBase}ch12.html#anchor"))
    }

    @Test
    fun `upgradeActivePreloadTo upgrades matching preload only`() {
        val controller = ReaderSessionController()
        controller.beginHiddenLoad(HiddenLoadPurpose.PRELOAD, "${ddiaBase}ch14.html")

        assertFalse(controller.upgradeActivePreloadTo(HiddenLoadPurpose.APPEND, "${ddiaBase}ch15.html"))
        assertTrue(controller.upgradeActivePreloadTo(HiddenLoadPurpose.APPEND, "${ddiaBase}ch14.html"))
        assertEquals(HiddenLoadPurpose.APPEND, controller.activePurpose)
    }

    @Test
    fun `shouldApplyBookToc ignores TOC belonging to another book`() {
        val controller = ReaderSessionController()
        assertFalse(
            controller.shouldApplyBookToc(
                "/library/view/designing-data-intensive-applications/9781098119058/",
                "${homlBase}preface01.html"
            )
        )
        assertTrue(
            controller.shouldApplyBookToc(
                "/library/view/hands-on-machine-learning/9781098125967/",
                "${homlBase}preface01.html"
            )
        )
    }

    @Test
    fun `computeOverallBookProgress weights chapters by duration`() {
        val toc = listOf(
            BookChapterMeta("${ddiaBase}ch01.html", "ch01.html", "Ch 1", duration = 100),
            BookChapterMeta("${ddiaBase}ch02.html", "ch02.html", "Ch 2", duration = 300)
        )
        val bookKey = "/library/view/designing-data-intensive-applications/9781098119058/"

        // 50% of chapter 1 = 50 / 400 = 12.5% -> 12
        assertEquals(
            12,
            ReaderSessionController.computeOverallBookProgress(
                "${ddiaBase}ch01.html", 50, bookKey, toc, emptyList()
            )
        )
        // 50% of chapter 2 = (100 + 150) / 400 = 62.5% -> 62
        assertEquals(
            62,
            ReaderSessionController.computeOverallBookProgress(
                "${ddiaBase}ch02.html", 50, bookKey, toc, emptyList()
            )
        )
        // Front matter before TOC starts at 0%
        assertEquals(
            0,
            ReaderSessionController.computeOverallBookProgress(
                "${ddiaBase}cover.html", 80, bookKey, toc, emptyList()
            )
        )
    }

    @Test
    fun `computeOverallBookProgress falls back to equal weight when durations are zero`() {
        val toc = listOf(
            BookChapterMeta("${ddiaBase}ch01.html", "ch01.html", "Ch 1", duration = 0),
            BookChapterMeta("${ddiaBase}ch02.html", "ch02.html", "Ch 2", duration = 0),
            BookChapterMeta("${ddiaBase}ch03.html", "ch03.html", "Ch 3", duration = 0),
            BookChapterMeta("${ddiaBase}ch04.html", "ch04.html", "Ch 4", duration = 0)
        )
        val bookKey = "/library/view/designing-data-intensive-applications/9781098119058/"

        assertEquals(
            50,
            ReaderSessionController.computeOverallBookProgress(
                "${ddiaBase}ch03.html", 0, bookKey, toc, emptyList()
            )
        )
    }

    @Test
    fun `findAdjacentTocUrl navigates top level chapters only`() {
        val toc = listOf(
            TocEntry("Ch 1", "${ddiaBase}ch01.html", isSub = false),
            TocEntry("1.1 Sub", "${ddiaBase}ch01.html#s1", isSub = true),
            TocEntry("Ch 2", "${ddiaBase}ch02.html", isSub = false),
            TocEntry("Ch 3", "${ddiaBase}ch03.html", isSub = false)
        )
        assertEquals("${ddiaBase}ch01.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}ch02.html", -1, toc))
        assertEquals("${ddiaBase}ch03.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}ch02.html", +1, toc))
        assertEquals("", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}ch01.html", -1, toc))
    }

    @Test
    fun `extractBookTitle strips pipe chapter prefix`() {
        assertEquals(
            "Site Reliability Engineering, 2nd Edition",
            ReaderSessionController.extractBookTitle(
                "23. Future of SRE | Site Reliability Engineering, 2nd Edition",
                "https://learning.oreilly.com/library/view/site-reliability-engineering/9781098119058/ch23.html"
            )
        )
        assertEquals(
            "Designing Data-Intensive Applications",
            ReaderSessionController.extractBookTitle(
                "10. Consistency and Consensus | Designing Data-Intensive Applications",
                "${ddiaBase}ch10.html"
            )
        )
    }

    @Test
    fun `extractBookTitle handles Universal Content Viewer and bare chapter titles`() {
        assertEquals(
            "The Year In Tech 2027",
            ReaderSessionController.extractBookTitle(
                "Universal Content Viewer",
                "https://learning.oreilly.com/library/view/the-year-in-tech-2027/9781234567890/ch01.html"
            )
        )
        assertEquals(
            "Martingales And Financial Mathematics",
            ReaderSessionController.extractBookTitle(
                "1 Elementary Probabilities and an Introduction to Stochastic Processes",
                "https://learning.oreilly.com/library/view/martingales-and-financial-mathematics/9781119999999/ch01.html"
            )
        )
        assertEquals(
            "Designing Data Intensive Applications",
            ReaderSessionController.extractBookTitle(
                "Replication",
                "${ddiaBase}ch05.html"
            )
        )
        assertEquals(
            "Designing Data Intensive Applications",
            ReaderSessionController.extractBookTitle(
                "About the Author",
                "${ddiaBase}about.html"
            )
        )
        assertEquals(
            "Designing Data-Intensive Applications",
            ReaderSessionController.extractBookTitle(
                "Designing Data-Intensive Applications | Chapter 5: Replication",
                "${ddiaBase}ch05.html"
            )
        )
        assertEquals(
            "Designing Data Intensive Applications",
            ReaderSessionController.extractBookTitle(
                "Chapter 5 - Replication",
                "${ddiaBase}ch05.html"
            )
        )
    }

    @Test
    fun `rewriteToActiveOrigin moves book urls across library proxies`() {
        val proxyTwoOrigin = "https://learning-oreilly-com.proxy2.example.org"
        assertEquals(
            "$proxyTwoOrigin/library/view/designing-data-intensive-applications/9781098119058/ch05.html?foo=1#sec2",
            ReaderSessionController.rewriteToActiveOrigin(
                "${ddiaBase}ch05.html?foo=1#sec2",
                proxyTwoOrigin
            )
        )
        assertEquals(
            "$proxyTwoOrigin/library/view/designing-data-intensive-applications/9781098119058/ch01.html",
            ReaderSessionController.rewriteToActiveOrigin(
                "https://learning.oreilly.com/library/view/designing-data-intensive-applications/9781098119058/ch01.html",
                "$proxyTwoOrigin/"
            )
        )
        // Non-O'Reilly URLs stay untouched.
        assertEquals(
            "https://example.com/some/page",
            ReaderSessionController.rewriteToActiveOrigin("https://example.com/some/page", proxyTwoOrigin)
        )
    }

    @Test
    fun `findCurrentTocIndex matches exact url or same chapter file`() {
        val toc = listOf(
            TocEntry("Ch 1", "${ddiaBase}ch01.html", isSub = false),
            TocEntry("Ch 2", "${ddiaBase}ch02.html", isSub = false),
            TocEntry("Ch 3", "${ddiaBase}ch03.html", isSub = false)
        )
        assertEquals(1, ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch02.html", toc))
        assertEquals(
            2,
            ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch03.html#section-3-1", toc)
        )
        assertEquals(
            0,
            ReaderSessionController.findCurrentTocIndex(
                "https://learning-oreilly-com.ezproxy.example.org/library/view/designing-data-intensive-applications/9781098119058/ch01.html?a=1",
                toc
            )
        )
        assertEquals(-1, ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch99.html", toc))
    }

    @Test
    fun `findCurrentTocIndex prefers exact fragment match for subsections`() {
        val toc = listOf(
            TocEntry("Ch 1", "${ddiaBase}ch01.html", isSub = false, depth = 0),
            TocEntry("1.1 Intro", "${ddiaBase}ch01.html#intro", isSub = true, depth = 1),
            TocEntry("1.2 Deep Dive", "${ddiaBase}ch01.html#deep", isSub = true, depth = 1),
            TocEntry("1.2.1 Detail", "${ddiaBase}ch01.html#detail", isSub = true, depth = 2),
            TocEntry("Ch 2", "${ddiaBase}ch02.html", isSub = false, depth = 0)
        )
        assertEquals(0, ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch01.html", toc))
        assertEquals(2, ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch01.html#deep", toc))
        assertEquals(3, ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch01.html#detail", toc))
        assertEquals(0, ReaderSessionController.findCurrentTocIndex("${ddiaBase}ch01.html#unknown", toc))
        assertEquals("${ddiaBase}ch02.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}ch01.html", +1, toc))
    }

    @Test
    fun `findAdjacentTocUrl works across proxy origins and nested part chapters`() {
        val proxyOneToc = listOf(
            TocEntry("Part I", "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/comptia-security-study/9781394211418/p01.xhtml", isSub = false, depth = 0),
            TocEntry("Ch 12", "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/comptia-security-study/9781394211418/c12.xhtml", isSub = true, depth = 1),
            TocEntry("Ch 13", "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/comptia-security-study/9781394211418/c13.xhtml", isSub = true, depth = 1),
            TocEntry("Ch 13.1", "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/comptia-security-study/9781394211418/c13.xhtml#s1", isSub = true, depth = 2),
            TocEntry("Ch 14", "https://learning-oreilly-com.ezproxy.example.org:4443/library/view/comptia-security-study/9781394211418/c14.xhtml", isSub = true, depth = 1)
        )
        val proxyTwoCurrent = "https://learning-oreilly-com.proxy2.example.org/library/view/comptia-security-study/9781394211418/c13.xhtml"
        assertEquals(
            "https://learning-oreilly-com.proxy2.example.org/library/view/comptia-security-study/9781394211418/c12.xhtml",
            ReaderSessionController.findAdjacentTocUrl(proxyTwoCurrent, -1, proxyOneToc)
        )
        assertEquals(
            "https://learning-oreilly-com.proxy2.example.org/library/view/comptia-security-study/9781394211418/c14.xhtml",
            ReaderSessionController.findAdjacentTocUrl(proxyTwoCurrent, +1, proxyOneToc)
        )
    }

    @Test
    fun `findAdjacentTocUrl does not skip chapters nested under Parts`() {
        val toc = listOf(
            TocEntry("Preface", "${ddiaBase}preface.html", isSub = false, depth = 0),
            TocEntry("Part I", "${ddiaBase}part1.html", isSub = false, depth = 0),
            TocEntry("Ch 1", "${ddiaBase}ch01.html", isSub = true, depth = 1),
            TocEntry("Ch 1.1", "${ddiaBase}ch01.html#s1", isSub = true, depth = 2),
            TocEntry("Ch 2", "${ddiaBase}ch02.html", isSub = true, depth = 1),
            TocEntry("Part II", "${ddiaBase}part2.html", isSub = false, depth = 0),
            TocEntry("Ch 3", "${ddiaBase}ch03.html", isSub = true, depth = 1)
        )
        assertEquals("${ddiaBase}part1.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}preface.html", +1, toc))
        assertEquals("${ddiaBase}ch01.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}part1.html", +1, toc))
        assertEquals("${ddiaBase}ch02.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}ch01.html", +1, toc))
        assertEquals("${ddiaBase}part2.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}ch02.html", +1, toc))
        assertEquals("${ddiaBase}ch02.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}part2.html", -1, toc))
        assertEquals("${ddiaBase}ch03.html", ReaderSessionController.findAdjacentTocUrl("${ddiaBase}part2.html", +1, toc))
    }

    @Test
    fun `resolveAdjacentChapterUrl prefers official TOC over stale DOM link except unlisted pages`() {
        val toc = listOf(
            TocEntry("Ch 1", "${ddiaBase}ch01.html", isSub = false, depth = 0),
            TocEntry("Ch 2", "${ddiaBase}ch02.html", isSub = false, depth = 0),
            TocEntry("Ch 3", "${ddiaBase}ch03.html", isSub = false, depth = 0)
        )
        // Stale DOM link skips ch02 -> official TOC wins.
        assertEquals(
            "${ddiaBase}ch02.html",
            ReaderSessionController.resolveAdjacentChapterUrl(
                currentUrl = "${ddiaBase}ch01.html",
                delta = +1,
                toc = toc,
                domCandidate = "${ddiaBase}ch03.html",
                hasOfficialToc = true
            )
        )
        // DOM link to unlisted front-matter (cover.html) is preserved.
        assertEquals(
            "${ddiaBase}cover.html",
            ReaderSessionController.resolveAdjacentChapterUrl(
                currentUrl = "${ddiaBase}ch01.html",
                delta = -1,
                toc = toc,
                domCandidate = "${ddiaBase}cover.html",
                hasOfficialToc = true
            )
        )
        // Current chapter not in TOC -> falls back to DOM link.
        assertEquals(
            "${ddiaBase}ch01.html",
            ReaderSessionController.resolveAdjacentChapterUrl(
                currentUrl = "${ddiaBase}cover.html",
                delta = +1,
                toc = toc,
                domCandidate = "${ddiaBase}ch01.html",
                hasOfficialToc = true
            )
        )
        // Cross-book DOM link is NOT treated as an unlisted page of this book -> TOC wins.
        assertEquals(
            "${ddiaBase}ch02.html",
            ReaderSessionController.resolveAdjacentChapterUrl(
                currentUrl = "${ddiaBase}ch01.html",
                delta = +1,
                toc = toc,
                domCandidate = "${homlBase}ch01.html",
                hasOfficialToc = true
            )
        )
        // Book overview DOM link is NOT treated as an unlisted chapter -> TOC wins.
        assertEquals(
            "",
            ReaderSessionController.resolveAdjacentChapterUrl(
                currentUrl = "${ddiaBase}ch01.html",
                delta = -1,
                toc = toc,
                domCandidate = ddiaBase,
                hasOfficialToc = true
            )
        )
    }

    @Test
    fun `upgradeActivePreloadTo preserves request token`() {
        val controller = ReaderSessionController()
        val req = controller.beginHiddenLoad(HiddenLoadPurpose.PRELOAD, "${ddiaBase}ch09.html")

        assertTrue(controller.upgradeActivePreloadTo(HiddenLoadPurpose.DISPLAY, "${ddiaBase}ch09.html"))
        assertEquals(req.token, controller.activeToken)
        assertEquals(HiddenLoadPurpose.DISPLAY, controller.activePurpose)
    }

    @Test
    fun `history title never comes from a chapter page`() {
        val url = "https://learning.oreilly.com/library/view/cryptography-algorithms/9781835080030/Text/cover.xhtml"
        val chapter = "A Brief History and Outline of Cryptography"
        assertEquals("Cryptography Algorithms", ReaderSessionController.pickHistoryTitle("", chapter, url))
        assertEquals("Stored Title", ReaderSessionController.pickHistoryTitle("Stored Title", chapter, url))
    }

    @Test
    fun `history screens show stored book titles as they are`() {
        val base = "https://learning.oreilly.com/library/view/"
        for ((title, slug) in listOf(
            "Introduction to Algorithms" to "introduction-to-algorithms",
            "97 Things Every Programmer Should Know" to "97-things-every",
            "C# 12 in a Nutshell" to "c-12-in"
        )) {
            assertEquals(title, ReaderSessionController.historyDisplayTitle(title, "$base$slug/9781234567890/ch01.html"))
        }
        assertEquals("C 12 In", ReaderSessionController.historyDisplayTitle("", "${base}c-12-in/9781234567890/"))
    }
}
