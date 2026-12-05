package app.auloud.player.library

import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderJobState
import app.auloud.player.ui.BookStatus
import app.auloud.player.ui.bookStatusOf
import app.auloud.player.ui.renderJobLine
import org.junit.Assert.assertEquals
import org.junit.Test

/** RD3: status mapping and layout choice (DESIGN.md: list under 600 dp, grid from 600 dp). */
class LibraryLayoutTest {

    private fun job(state: RenderJobState, total: Int = 10) = RenderJobProgress(3, total, state)

    private data class Row(
        val renderState: String?,
        val job: RenderJobProgress?,
        val missing: Boolean,
        val status: BookStatus?,
        val line: String?
    )

    @Test fun statusAndJobLineTable() {
        val running = job(RenderJobState.RUNNING)
        val rows = listOf(
            Row(null, null, false, null, null),
            Row("none", null, false, BookStatus.LiveVoice, null),
            Row("partial", null, false, BookStatus.PartlyMade, null),
            Row("complete", null, false, BookStatus.Ready, null),
            Row("complete", null, true, null, null),
            Row("none", running, true, null, "Making audio 30%"),
            Row("none", running, false, BookStatus.PartlyMade, "Making audio 30%"),
            Row("none", job(RenderJobState.QUEUED), false, BookStatus.PartlyMade, "Paused at 30%"),
            Row("none", job(RenderJobState.PAUSED), false, BookStatus.PartlyMade, "Paused at 30%"),
            Row("none", job(RenderJobState.INTERRUPTED), false, BookStatus.PartlyMade, "Paused at 30%"),
            Row("none", job(RenderJobState.FAILED), false, BookStatus.LiveVoice, "Making audio failed"),
            Row("none", job(RenderJobState.DONE), false, BookStatus.LiveVoice, null),
            Row("none", job(RenderJobState.CANCELLED), false, BookStatus.LiveVoice, null),
            Row("none", job(RenderJobState.RUNNING, total = 0), false, BookStatus.LiveVoice, null),
            Row("complete", job(RenderJobState.DONE), false, BookStatus.Ready, null)
        )
        for (r in rows) {
            assertEquals("status for $r", r.status, bookStatusOf(r.renderState, r.job, r.missing))
            assertEquals("line for $r", r.line, renderJobLine(r.job))
        }
    }

    @Test fun compactWidthIsList() {
        assertEquals(LibraryLayout.List, libraryLayoutFor(599))
        assertEquals(LibraryLayout.List, libraryLayoutFor(360))
    }

    @Test fun mediumAndExpandedWidthIsGrid() {
        assertEquals(LibraryLayout.Grid, libraryLayoutFor(600))
        assertEquals(LibraryLayout.Grid, libraryLayoutFor(1280))
    }

    @Test fun navChromeSwitchesAt600() {
        assertEquals(NavChrome.Bar, navChromeFor(599))
        assertEquals(NavChrome.Rail, navChromeFor(600))
    }

    @Test fun railHidesWhenCollapsedAndNeverOnNarrow() {
        assertEquals(true, navRailVisible(600, collapsed = false))
        assertEquals(false, navRailVisible(600, collapsed = true))
        assertEquals(false, navRailVisible(599, collapsed = false))
    }

    @Test fun gridColumnsAreWholeCoversWithGaps() {
        // 600 dp - 2 x 16 dp padding = 568; 4 x 120 + 3 x 16 = 528 fits, 5 does not.
        assertEquals(4, gridColumnsFor(600))
        // 1280 - 32 = 1248; 8 x 120 + 7 x 16 = 1072, 9 x 120 + 8 x 16 = 1208, 10 = 1344.
        assertEquals(9, gridColumnsFor(1280))
        assertEquals(1, gridColumnsFor(100))
    }
}
