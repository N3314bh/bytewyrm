package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingProgressTest {

    @Test
    fun keepsOnlyTheLatestPositionAndSchedulesOnce() {
        val pending = PendingProgress()
        assertTrue(pending.record("a", 1))
        assertFalse(pending.record("a", 2))
        assertEquals("a" to 2, pending.take())
        assertNull(pending.take())
        assertTrue(pending.record("b", 3))
    }

    @Test
    fun blankUrlIsIgnored() {
        val pending = PendingProgress()
        assertFalse(pending.record("", 0))
        assertNull(pending.take())
    }
}
