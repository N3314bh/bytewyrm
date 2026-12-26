package app.libraryproxyreader.auth

import app.libraryproxyreader.auth.SessionProbe.Status
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionProbeTest {

    private val url = "https://learning-oreilly-com.proxy.example.org/api/v2/search/?query=a"

    private fun read(code: Int, location: String? = null, body: String = "") =
        SessionProbe.read(url, code, location) { body }

    @Test
    fun jsonResultsMeanSignedIn() {
        assertEquals(Status.SIGNED_IN, read(200, body = """{"results":[]}""").status)
    }

    @Test
    fun unauthorizedOrALoginPageMeanSignedOut() {
        assertEquals(Status.SIGNED_OUT, read(401).status)
        assertEquals(Status.SIGNED_OUT, read(200, body = "<html>Sign in</html>").status)
        assertEquals(Status.SIGNED_OUT, read(302, "https://login.proxy.example.org/login?url=x").status)
        assertEquals(Status.SIGNED_OUT, read(302, "/accounts/login-academic-check/").status)
    }

    @Test
    fun redirectWithinOreillyIsFollowed() {
        val step = read(301, "/api/v2/search/?query=a&x=1")
        assertEquals("https://learning-oreilly-com.proxy.example.org/api/v2/search/?query=a&x=1", step.follow)
    }

    @Test
    fun outagesAndBotBlocksAreIgnored() {
        listOf(403, 429, 500, 503).forEach { assertEquals(Status.UNKNOWN, read(it).status) }
        assertEquals(Status.UNKNOWN, read(302).status)
    }
}
