package app.auloud.player.render

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamRenderPauseTest {
    private val pause = StreamRenderPause()

    @Test
    fun failedHandoffWaitsForTheOwnedLoopAndResumesOnce() = runTest {
        val loop = Job()
        assertTrue(pause.claim("b", loop))
        assertFalse(pause.takeAfterPause("a", loop))
        assertFalse(pause.takeAfterPause("b", Job()))
        val result = async(start = CoroutineStart.UNDISPATCHED) { pause.takeAfterPause("b", loop) }
        assertFalse(result.isCompleted)
        loop.complete()
        assertTrue(result.await())
        assertFalse(pause.takeAfterPause("b", loop))
    }

    @Test
    fun userPauseWhileFinishingTheSentenceRevokesAutomaticResume() = runTest {
        val loop = Job()
        assertTrue(pause.claim("b", loop))
        val result = async(start = CoroutineStart.UNDISPATCHED) { pause.takeAfterPause("b", loop) }
        pause.clear()
        loop.complete()
        assertFalse(result.await())
    }
}
