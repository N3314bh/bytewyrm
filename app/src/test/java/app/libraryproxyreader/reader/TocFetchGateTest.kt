package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TocFetchGateTest {

    private val book = "/library/view/a/1/"

    @Test
    fun beginTracksOneRequestPerBook() {
        val gate = TocFetchGate()
        assertTrue(gate.begin(book))
        assertFalse(gate.begin(book))
        assertTrue(gate.isPending)
        assertTrue(gate.begin("/library/view/b/2/"))
        assertEquals("/library/view/b/2/", gate.pendingBookKey)
    }

    @Test
    fun retriesStopAfterMaxAttempts() {
        val gate = TocFetchGate(maxAttempts = 3)
        gate.begin(book)
        assertTrue(gate.retryAfterFailure(book))
        assertTrue(gate.retryAfterFailure(book))
        assertFalse(gate.retryAfterFailure(book))
    }

    @Test
    fun failureForAnotherBookIsIgnored() {
        val gate = TocFetchGate()
        gate.begin(book)
        assertFalse(gate.retryAfterFailure("/library/view/b/2/"))
    }

    @Test
    fun resetAllowsAFreshRequest() {
        val gate = TocFetchGate()
        gate.begin(book)
        gate.reset()
        assertFalse(gate.isPending)
        assertTrue(gate.begin(book))
    }

    @Test
    fun repeatedGiveUpsStopAutomaticRetriesButNotUserOnes() {
        val gate = TocFetchGate(maxGiveUps = 2)
        repeat(2) {
            assertTrue(gate.begin(book))
            gate.giveUp()
        }
        assertFalse(gate.begin(book))
        assertTrue(gate.begin(book, userRequested = true))
    }
}
