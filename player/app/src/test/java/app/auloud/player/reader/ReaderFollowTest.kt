package app.auloud.player.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RA5: follow/scroll rules on plain JVM.
 */
class ReaderFollowTest {

    @Test
    fun button_hiddenWhileFollowing() {
        assertFalse(shouldShowBackToNow(FollowState.Following, 5, 0..3))
    }

    @Test
    fun button_showsWhenDetachedAndCurrentOffScreen() {
        assertTrue(shouldShowBackToNow(FollowState.Detached, 9, 0..3))
    }

    @Test
    fun button_hiddenWhenDetachedButCurrentVisible() {
        assertFalse(shouldShowBackToNow(FollowState.Detached, 2, 0..3))
    }

    @Test
    fun button_showsWhenDetachedAndBlockUnknown() {
        assertTrue(shouldShowBackToNow(FollowState.Detached, null, 0..3))
    }

    @Test
    fun offset_lineInTopThird_snapsToBlockTop() {
        // Line at 100 px, viewport 900 (third = 300): already above the line.
        assertEquals(0, scrollOffsetForLine(100f, 900))
    }

    @Test
    fun offset_landsLineInUpperThird() {
        // Line at 700 px, viewport 900: offset 400 puts the line at 300.
        assertEquals(400, scrollOffsetForLine(700f, 900))
    }

    @Test
    fun offset_degenerateInputs_yieldZero() {
        assertEquals(0, scrollOffsetForLine(500f, 0))
        assertEquals(0, scrollOffsetForLine(0f, 900))
        assertEquals(0, scrollOffsetForLine(-10f, 900))
    }

    @Test
    fun autoScroll_lineComfortablyOnScreen_skips() {
        // Viewport 900: a line at 300 (block top 200 + line 100) is in the band.
        assertEquals(null, autoScrollTarget(4, 200, 100f, 900))
    }

    @Test
    fun autoScroll_lineBelowBand_scrollsToUpperThird() {
        // Line at 100 + 700 = 800 > 0.6 * 900: scroll, offset puts it at 300.
        assertEquals(AutoScrollTarget(4, 400), autoScrollTarget(4, 100, 700f, 900))
    }

    @Test
    fun autoScroll_lineAboveViewport_scrolls() {
        assertEquals(AutoScrollTarget(4, 0), autoScrollTarget(4, -400, 100f, 900))
    }

    @Test
    fun autoScroll_unmeasuredBlock_scrollsToBlockTop() {
        assertEquals(AutoScrollTarget(7, 0), autoScrollTarget(7, null, null, 900))
    }

    @Test
    fun autoScroll_blockVisibleButNoLayout_usesBlockTop() {
        assertEquals(null, autoScrollTarget(2, 100, null, 900))
        assertEquals(AutoScrollTarget(2, 0), autoScrollTarget(2, 700, null, 900))
    }

    @Test
    fun autoScroll_identicalTargetInFlight_notRestarted() {
        val t = AutoScrollTarget(3, 400)
        assertFalse(shouldRestartAutoScroll(inFlight = t, new = AutoScrollTarget(3, 400)))
        assertTrue(shouldRestartAutoScroll(inFlight = t, new = AutoScrollTarget(4, 0)))
        assertTrue(shouldRestartAutoScroll(inFlight = null, new = t))
    }

    @Test
    fun autoScroll_sameBlockDifferentOffset_restarts() {
        // A paragraph taller than the viewport: a later sentence needs a new offset.
        assertTrue(shouldRestartAutoScroll(AutoScrollTarget(3, 400), AutoScrollTarget(3, 1200)))
    }

}
