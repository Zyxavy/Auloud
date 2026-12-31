package app.auloud.player.playback

import app.auloud.player.tts.StreamCore
import app.auloud.player.tts.StreamSentence
import app.auloud.player.tts.TtsRole
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SystemSpeechWatchdogTest {
    private val core = StreamCore(listOf(
        StreamSentence(7, "First", TtsRole.Narrator),
        StreamSentence(8, "Last", TtsRole.Narrator),
    ))
    private var expiries = 0

    @Test
    fun noCallbacksReportsOnceAndLeavesPauseToPlayer() = runTest {
        val watch = SystemSpeechWatchdog(this, { 1f }) { expiries++ }
        core.start(8)
        watch.observe(core)
        testScheduler.advanceTimeBy(20_000)
        watch.observe(core) // No progress, so no deadline extension.
        testScheduler.advanceTimeBy(15_000)
        assertEquals(1, expiries)
        assertEquals(8, core.pause())
        assertEquals("s1:8", core.resume().first().id)
    }

    @Test
    fun missingFinalDoneReportsExpiryWithoutChangingPlayback() = runTest {
        val watch = SystemSpeechWatchdog(this, { 1f }) { expiries++ }
        val (first, last) = core.start(7)
        watch.observe(core)
        core.onStart(first.id)
        core.onDone(first.id)
        watch.observe(core)
        core.onStart(last.id)
        watch.observe(core)
        testScheduler.advanceTimeBy(40_000)
        assertEquals(StreamCore.Status.Playing, core.status)
        assertEquals(8, core.pause())
        assertEquals(1, expiries)
        core.onDone(last.id)
        assertEquals("s1:8", core.resume().first().id)
    }

    @Test
    fun slowLongSpeechAndUserPauseDoNotTimeOut() = runTest {
        val watch = SystemSpeechWatchdog(this, { 0.5f }) { expiries++ }
        val long = StreamCore(listOf(StreamSentence(9, "a".repeat(200), TtsRole.Narrator)))
        val id = long.start(9).first().id
        long.onStart(id)
        watch.observe(long)
        testScheduler.advanceTimeBy(130_000)
        assertEquals(StreamCore.Status.Playing, long.status)
        long.pause()
        watch.cancel()
        testScheduler.advanceTimeBy(600_000)
        assertEquals(0, expiries)
    }
}
