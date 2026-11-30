package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SleepControllerTest {

    private val player = mockk<Player>(relaxed = true) {
        every { currentPosition } returns 0L
        every { currentMediaItemIndex } returns 0
    }
    private var streamAt: StreamPosition? = null
    private var now = 1_000L
    private val saves = mutableListOf<String>()

    private fun TestScope.controller() = SleepController(
        scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
        currentPlayer = { player },
        streamPosition = { streamAt },
        chapterDuration = { 60_000L },
        saveNow = { saves += it },
        uptimeMs = { now },
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        SkipNoticeMonitor.clear()
        SleepTimerMonitor.publish(active = false, remainingMs = null)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        SkipNoticeMonitor.clear()
    }

    @Test
    fun unknownOptionChangesNothing() = runTest {
        controller().applySleepOption("Bogus")
        verify(exactly = 0) { player.volume = any() }
        assertFalse(SleepTimerMonitor.active)
    }

    @Test
    fun timedOptionCountsDownThenPausesAndSaves() = runTest {
        val c = controller()
        c.applySleepOption("Min15")
        advanceTimeBy(1_001L)
        assertTrue(SleepTimerMonitor.active)
        assertEquals(15 * 60_000L, SleepTimerMonitor.remainingMs)
        now += 15 * 60_000L
        advanceTimeBy(1_000L)
        verify { player.pause() }
        assertEquals(listOf("sleep-timer"), saves)
        assertFalse(SleepTimerMonitor.active)
    }

    @Test
    fun endOfChapterIsRefusedOnTheStream() = runTest {
        streamAt = StreamPosition(chapterPos = 3, chapterSize = 40)
        controller().applySleepOption("EndOfChapter")
        assertEquals(PlaybackService.SLEEP_END_OF_CHAPTER_ON_STREAM, SkipNoticeMonitor.consume())
        assertFalse(SleepTimerMonitor.active)
    }

    @Test
    fun aTimerMovingOntoTheStreamRefusesOnTheNextTick() = runTest {
        val c = controller()
        c.applySleepOption("EndOfChapter")
        advanceTimeBy(1_001L)
        assertTrue(SleepTimerMonitor.active)
        streamAt = StreamPosition(chapterPos = 3, chapterSize = 40)
        advanceTimeBy(1_000L)
        assertEquals(PlaybackService.SLEEP_END_OF_CHAPTER_ON_STREAM, SkipNoticeMonitor.consume())
        assertFalse(SleepTimerMonitor.active)
        verify(exactly = 0) { player.pause() }
    }

    @Test
    fun offCancelsTheCountdownAndRestoresVolume() = runTest {
        val c = controller()
        c.applySleepOption("Min15")
        advanceTimeBy(1_001L)
        c.applySleepOption("Off")
        advanceTimeBy(5_000L)
        verify { player.volume = 1f }
        assertFalse(SleepTimerMonitor.active)
    }
}
