package app.auloud.player.playback

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class RenderedPlayerListenerTest {

    private val player = mockk<Player>(relaxed = true) {
        every { currentMediaItemIndex } returns 1
        every { hasNextMediaItem() } returns true
        every { currentMediaItem } returns null
    }
    private val recorder = mockk<ProgressRecorder>(relaxed = true)
    private var advanceResult = false
    private val listener = RenderedPlayerListener({ player }, recorder, { advanceResult })

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 0L
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        SkipNoticeMonitor.clear()
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        unmockkStatic(SystemClock::class)
        SkipNoticeMonitor.clear()
    }

    private fun error(code: Int) = PlaybackException("e$code", null, code)

    @Test
    fun saveTriggers() {
        listener.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        verify { recorder.saveNow("chapter-change") }

        val info = mockk<Player.PositionInfo>(relaxed = true)
        listener.onPositionDiscontinuity(info, info, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        verify(exactly = 0) { recorder.saveNow("seek") }
        listener.onPositionDiscontinuity(info, info, Player.DISCONTINUITY_REASON_SEEK)
        verify(exactly = 1) { recorder.saveNow("seek") }

        every { player.playbackState } returns Player.STATE_READY
        listener.onIsPlayingChanged(false)
        verify(exactly = 1) { recorder.saveNow("pause") }
        every { player.playbackState } returns Player.STATE_ENDED
        listener.onIsPlayingChanged(false)
        verify(exactly = 1) { recorder.saveNow("pause") }
    }

    @Test
    fun endedAdvancesBeforeItSavesFinished() {
        advanceResult = true
        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        verify(exactly = 0) { recorder.saveFinishedNow() }
        advanceResult = false
        listener.onPlaybackStateChanged(Player.STATE_ENDED)
        verify(exactly = 1) { recorder.saveFinishedNow() }
    }

    @Test
    fun aBadChapterIsSkippedThenRepeatedMissingFilesPause() {
        every { player.pause() } just Runs
        listener.onPlayerError(error(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        verify { player.seekToNextMediaItem() }
        verify { player.prepare() }
        assertEquals("Skipped chapter 2 - file unreadable", SkipNoticeMonitor.consume())

        listener.onPlayerError(error(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        verify { player.pause() }
        assertEquals("Storage unavailable - playback paused", SkipNoticeMonitor.consume())
    }

    @Test
    fun readyEndsTheErrorStreak() {
        listener.onPlayerError(error(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        listener.onPlaybackStateChanged(Player.STATE_READY)
        listener.onPlayerError(error(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        verify(exactly = 0) { player.pause() }
    }

    @Test
    fun theLastChapterFailingStopsThePlayer() {
        every { player.hasNextMediaItem() } returns false
        listener.onPlayerError(error(PlaybackException.ERROR_CODE_DECODING_FAILED))
        verify { player.stop() }
    }
}
