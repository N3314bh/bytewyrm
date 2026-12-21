package app.libraryproxyreader.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRequestFilterTest {

    @Test
    fun blocksTrackerDomainsAndSubdomains() {
        assertTrue(EngineRequestFilter.isBlockedTrackerHost("google-analytics.com"))
        assertTrue(EngineRequestFilter.isBlockedTrackerHost("www.google-analytics.com"))
        assertTrue(EngineRequestFilter.isBlockedTrackerHost("bam.nr-data.net"))
    }

    @Test
    fun neverBlocksOreillyProxiesOrLookalikes() {
        assertFalse(EngineRequestFilter.isBlockedTrackerHost("learning.oreilly.com"))
        assertFalse(EngineRequestFilter.isBlockedTrackerHost("learning-oreilly-com.ezproxy.lib.org"))
        // Suffix match must be on a label boundary.
        assertFalse(EngineRequestFilter.isBlockedTrackerHost("notsentry.io"))
    }

    @Test
    fun heavyAssetsBlockedOnlyWhenEngineHidden() {
        assertTrue(EngineRequestFilter.shouldBlock("cdn.example.com", "/fonts/a.woff2", skipHeavyAssets = true))
        assertFalse(EngineRequestFilter.shouldBlock("cdn.example.com", "/fonts/a.woff2", skipHeavyAssets = false))
        assertFalse(EngineRequestFilter.shouldBlock("cdn.example.com", "/images/fig1.png", skipHeavyAssets = true))
        assertFalse(EngineRequestFilter.shouldBlock("cdn.example.com", "", skipHeavyAssets = true))
    }

    @Test
    fun trackersBlockedEvenWhileUserIsSigningIn() {
        assertTrue(EngineRequestFilter.shouldBlock("segment.io", "/v1/t", skipHeavyAssets = false))
        assertFalse(EngineRequestFilter.shouldBlock("", "/v1/t", skipHeavyAssets = false))
    }
}
