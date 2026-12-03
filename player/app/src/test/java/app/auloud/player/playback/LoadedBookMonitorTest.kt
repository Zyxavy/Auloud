package app.auloud.player.playback

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** RD4: the monitor the shell observes to know whether a book is loaded. */
class LoadedBookMonitorTest {

    @After fun reset() = LoadedBookMonitor.clear()

    @Test fun setsAndClears() {
        assertNull(LoadedBookMonitor.bookId.value)
        LoadedBookMonitor.set("book-1")
        assertEquals("book-1", LoadedBookMonitor.bookId.value)
        LoadedBookMonitor.clear()
        assertNull(LoadedBookMonitor.bookId.value)
    }
}
