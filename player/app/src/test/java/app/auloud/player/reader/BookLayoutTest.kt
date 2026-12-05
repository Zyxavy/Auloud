package app.auloud.player.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class BookLayoutTest {
    @Test fun playerOnlyWhenNotReadingAlong() {
        for (w in listOf(0, 600, 839, 840, 2000)) {
            assertEquals(BookPaneLayout.PlayerOnly, bookPaneLayoutFor(w, false))
        }
    }

    @Test fun widthBreakpoint() {
        assertEquals(BookPaneLayout.Stacked, bookPaneLayoutFor(839, true))
        assertEquals(BookPaneLayout.SideBySide, bookPaneLayoutFor(840, true))
    }
}
