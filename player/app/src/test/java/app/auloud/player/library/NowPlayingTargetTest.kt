package app.auloud.player.library

import app.auloud.player.playback.PlaybackState
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** RD4: Now playing tab rule. Null target means the tab is disabled. */
class NowPlayingTargetTest {
    @Test fun nothingLoadedNothingOpenIsDisabled() = assertNull(nowPlayingTarget(null, null))

    @Test fun loadedBookIsTheTarget() = assertEquals("a", nowPlayingTarget("a", null))

    @Test fun openBookWinsOverLoaded() = assertEquals("b", nowPlayingTarget("a", "b"))

    @Test fun openBookEnablesTabWithNothingLoaded() = assertEquals("b", nowPlayingTarget(null, "b"))

    @Test
    fun miniPlayerEmitsOnlyVisibleChanges() = runTest {
        val playing = PlaybackState(isConnected = true, isPlaying = true, chapterTitle = "One")
        val states = flowOf(
            playing,
            playing.copy(positionMs = 500, streamSid = 1),
            playing.copy(positionMs = 1_000, streamSid = 2, sleepRemainingMs = 30_000),
            playing.copy(isPlaying = false),
            playing.copy(chapterTitle = "Two"),
            PlaybackState()
        ).nowPlayingState().toList()
        assertEquals(
            listOf(
                NowPlayingState(true, true, "One"),
                NowPlayingState(true, false, "One"),
                NowPlayingState(true, true, "Two"),
                NowPlayingState()
            ),
            states
        )
    }
}
