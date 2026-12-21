package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ImageSamplingTest {

    @Test
    fun shrinksOnlyWhileStayingAtLeastTheMinimumWidth() {
        assertEquals(1, sampleSizeFor(1999, 1000))
        assertEquals(2, sampleSizeFor(2000, 1000))
        assertEquals(4, sampleSizeFor(4000, 1000))
        assertEquals(1, sampleSizeFor(500, 1000))
    }

    @Test
    fun zeroMinimumKeepsFullSize() {
        assertEquals(1, sampleSizeFor(8000, 0))
    }
}
