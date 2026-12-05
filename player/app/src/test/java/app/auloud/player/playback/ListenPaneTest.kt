package app.auloud.player.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class ListenPaneTest {
    private val d = listOf(100L, 200L, 300L)

    @Test fun timeLeftMiddleChapter() = assertEquals(450L, bookTimeLeftMs(d, 1, 50L))
    @Test fun timeLeftLastChapter() = assertEquals(100L, bookTimeLeftMs(d, 2, 200L))
    @Test fun timeLeftPositionPastDurationClamps() = assertEquals(300L, bookTimeLeftMs(d, 1, 999L))
    @Test fun timeLeftEmptyList() = assertEquals(0L, bookTimeLeftMs(emptyList(), 0, 0L))
    @Test fun timeLeftIndexOutOfRange() {
        assertEquals(0L, bookTimeLeftMs(d, 3, 0L))
        assertEquals(0L, bookTimeLeftMs(d, -1, 0L))
    }

    @Test fun formatTimeLeftCases() {
        assertEquals("Less than a minute left", formatTimeLeft(0L))
        assertEquals("Less than a minute left", formatTimeLeft(59_999L))
        assertEquals("1 min left", formatTimeLeft(60_000L))
        assertEquals("3 h left", formatTimeLeft(3_600_000L * 3))
        assertEquals("3 h 12 min left", formatTimeLeft(3_600_000L * 3 + 12 * 60_000L))
    }

    @Test fun railStyleThreshold() {
        assertEquals(RailStyle.Segments, railStyleFor(150))
        assertEquals(RailStyle.Continuous, railStyleFor(151))
    }
}
