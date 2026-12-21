package app.libraryproxyreader.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryDeletionTest {

    private val host = "https://learning-oreilly-com.proxy.example.org"
    private val book = "$host/library/view/some-book/9781111111111"

    private fun select(stored: List<String>, url: String) =
        ReaderSessionController.historyUrlsForBook(stored, url)

    @Test
    fun selectsEveryEntryOfTheBookOnly() {
        val mine = listOf(
            "$book/ch01.html",
            "https://learning.oreilly.com/library/view/some-book/9781111111111/ch02.html",
            "$host/library/view/Some-Book/9781111111111/ch03.html?x=1#frag",
            book,
            "$book/"
        )
        val others = listOf(
            "$host/library/view/some-book/9782222222222/ch01.html",
            "$host/library/view/some-book/97811111111112/ch01.html",
            "$host/library/view/other-book/9783333333333/ch01.html"
        )
        assertEquals(mine, select(mine + others, "$book/ch01.html"))
        assertEquals(mine, select(mine + others, book))
    }

    @Test
    fun selectsVideosAndCoursesByTheirOwnKey() {
        val video = "$host/videos/a-video/9784444444444/9784444444444-video1/"
        val course = "$host/course/a-course/9785555555555/part1/"
        assertEquals(listOf(video), select(listOf(video, course), video))
        assertEquals(listOf(course), select(listOf(video, course), course))
    }

    @Test
    fun blankOrUnknownUrlSelectsNothing() {
        val stored = listOf("$book/ch01.html")
        assertEquals(emptyList<String>(), select(stored, ""))
        assertEquals(emptyList<String>(), select(stored, "$host/library/view/nope/9786666666666/a.html"))
    }
}
