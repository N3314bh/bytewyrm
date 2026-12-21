package app.libraryproxyreader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlUtilsTest {

    @Test
    fun recognisesOreillyAndProxiedHosts() {
        assertTrue(UrlUtils.isOreillyHost("learning.oreilly.com"))
        assertTrue(UrlUtils.isOreillyHost("LEARNING.OREILLY.COM"))
        assertTrue(UrlUtils.isOreillyHost("learning-oreilly-com.ezproxy.example.org"))
        assertFalse(UrlUtils.isOreillyHost("ezproxy.example.org"))
        assertFalse(UrlUtils.isOreillyHost(""))
    }

    @Test
    fun normalizeAddsSchemeOnlyWhenMissing() {
        assertEquals("https://lib.org/login", UrlUtils.normalizeUrl("  lib.org/login "))
        assertEquals("http://lib.org", UrlUtils.normalizeUrl("http://lib.org"))
        assertEquals("HTTPS://lib.org", UrlUtils.normalizeUrl("HTTPS://lib.org"))
    }

    @Test
    fun isHttpUrlIsCaseInsensitive() {
        assertTrue(UrlUtils.isHttpUrl("HTTPS://x.org"))
        assertTrue(UrlUtils.isHttpUrl("http://x.org"))
        assertFalse(UrlUtils.isHttpUrl("python tutorial"))
        assertFalse(UrlUtils.isHttpUrl("ftp://x.org"))
    }
}
