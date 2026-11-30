package app.auloud.player.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamReportTest {

    @Test
    fun advancingReportsBufferingAndPlayWhenReadySoTheServiceStaysForeground() {
        assertEquals(Player.STATE_BUFFERING, StreamReport.playbackState(true, ended = true, advancing = true))
        assertTrue(StreamReport.playWhenReady(playing = false, advancing = true))
    }

    @Test
    fun realEndReportsEnded() {
        assertEquals(Player.STATE_ENDED, StreamReport.playbackState(true, ended = true, advancing = false))
        assertFalse(StreamReport.playWhenReady(playing = false, advancing = false))
    }

    @Test
    fun idleAndReady() {
        assertEquals(Player.STATE_IDLE, StreamReport.playbackState(false, ended = false, advancing = false))
        assertEquals(Player.STATE_READY, StreamReport.playbackState(true, ended = false, advancing = false))
    }
}
