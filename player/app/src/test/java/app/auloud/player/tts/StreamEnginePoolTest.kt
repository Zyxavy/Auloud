package app.auloud.player.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamEnginePoolTest {
    private val engines = mutableListOf<FakeStreamTtsDriver>()
    private val pool = StreamEnginePool { FakeStreamTtsDriver().also { engines.add(it) } }

    @Test
    fun reusedEngineIgnoresOldCallbacksAndDeferredRelease() {
        val first = pool.acquire()
        first.speak("First", "voice", 1f, 1f, "s0:1")
        first.playSilence(200, "s0:1:p")
        first.shutdown()
        val second = pool.acquire()
        val events = mutableListOf<String>()
        second.setListener(object : StreamTtsListener {
            override fun onStart(utteranceId: String) { events += "start $utteranceId" }
            override fun onDone(utteranceId: String) { events += "done $utteranceId" }
            override fun onError(utteranceId: String, failure: StreamFailure) { events += "error $utteranceId" }
            override fun onRangeStart(utteranceId: String, start: Int, end: Int) {
                events += "range $utteranceId $start $end"
            }
        })
        second.speak("Second", "other", 1.2f, 0.8f, "s0:1")
        second.playSilence(200, "s0:1:p")
        assertFalse(first.stop())
        first.shutdown()
        val engine = engines.single()
        assertEquals(1, engine.stops)
        val old = engine.speaks.first().id
        val current = engine.speaks.last().id
        assertNotEquals(old, current)
        engine.emitStart(old)
        engine.emitRange(old, 0, 5)
        engine.emitDone(engine.silences.first().id)
        engine.emitError(old)
        engine.emitStart(current)
        engine.emitRange(current, 1, 4)
        engine.emitDone(engine.silences.last().id)
        assertEquals(listOf("start s0:1", "range s0:1 1 4", "done s0:1:p"), events)
        second.shutdown()
        pool.close()
        assertTrue(engine.shutDown)
    }

    @Test
    fun overlappingBuildsNeverShareAnEngineAndOnlyOneIdleEngineSurvives() {
        val first = pool.acquire()
        val second = pool.acquire()
        assertEquals(2, engines.size)
        second.shutdown()
        first.shutdown()
        assertTrue(engines.first().shutDown)
        assertFalse(engines.last().shutDown)
        val pending = pool.acquire()
        pool.close()
        pending.shutdown()
        assertTrue(engines.last().shutDown)
    }

    @Test
    fun failedInitializationAndMissingOfflineVoicesForceFreshEngines() {
        val pending = pool.acquire()
        engines.single().isReady = false
        pending.shutdown()
        val missing = pool.acquire()
        assertTrue(missing.offlineVoiceNames().isEmpty())
        missing.shutdown()
        assertEquals(2, engines.size)
        assertTrue(engines.all { it.shutDown })
    }
}
