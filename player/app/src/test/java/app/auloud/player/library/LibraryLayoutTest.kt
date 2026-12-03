package app.auloud.player.library

import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderJobState
import app.auloud.player.ui.BookStatus
import app.auloud.player.ui.bookStatusOf
import org.junit.Assert.assertEquals
import org.junit.Test

/** RD3: status mapping and layout choice (DESIGN.md: list under 600 dp, grid from 600 dp). */
class LibraryLayoutTest {

    @Test fun legacyAndCompleteBooksAreReady() {
        assertEquals(BookStatus.Ready, bookStatusOf(null, null))
        assertEquals(BookStatus.Ready, bookStatusOf("complete", null))
    }

    @Test fun partialBookIsPartlyMade() {
        assertEquals(BookStatus.PartlyMade, bookStatusOf("partial", null))
    }

    @Test fun unrenderedBookStreamsWithLiveVoice() {
        assertEquals(BookStatus.LiveVoice, bookStatusOf("none", null))
    }

    @Test fun activeJobOnUnrenderedBookIsPartlyMade() {
        val job = RenderJobProgress(done = 3, total = 10, state = RenderJobState.RUNNING)
        assertEquals(BookStatus.PartlyMade, bookStatusOf("none", job))
    }

    @Test fun finishedJobDoesNotOverrideManifest() {
        val job = RenderJobProgress(done = 10, total = 10, state = RenderJobState.DONE)
        assertEquals(BookStatus.LiveVoice, bookStatusOf("none", job))
    }

    @Test fun compactWidthIsList() {
        assertEquals(LibraryLayout.List, libraryLayoutFor(599))
        assertEquals(LibraryLayout.List, libraryLayoutFor(360))
    }

    @Test fun mediumAndExpandedWidthIsGrid() {
        assertEquals(LibraryLayout.Grid, libraryLayoutFor(600))
        assertEquals(LibraryLayout.Grid, libraryLayoutFor(1280))
    }

    @Test fun gridColumnsAreWholeCoversWithGaps() {
        // 600 dp - 2 x 16 dp padding = 568; 4 x 120 + 3 x 16 = 528 fits, 5 does not.
        assertEquals(4, gridColumnsFor(600))
        // 1280 - 32 = 1248; 8 x 120 + 7 x 16 = 1072, 9 x 120 + 8 x 16 = 1208, 10 = 1344.
        assertEquals(9, gridColumnsFor(1280))
        assertEquals(1, gridColumnsFor(100))
    }
}
