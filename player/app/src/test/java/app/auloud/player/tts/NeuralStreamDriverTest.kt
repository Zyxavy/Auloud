package app.auloud.player.tts

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NeuralStreamDriverTest {

    // -- deterministic test doubles ------------------------------------------

    private data class Waiter(val lock: ReentrantLock, val condition: Condition)

    private inner class FakeStreamClock : StreamClock {
        private val clockLock = ReentrantLock()
        @Volatile
        private var currentMs = 0L
        private val waiters = CopyOnWriteArrayList<Waiter>()
        private val sinks = CopyOnWriteArrayList<FakePcmAudioSink>()

        override fun nowMs(): Long = currentMs

        override fun await(lock: ReentrantLock, condition: Condition, timeoutMs: Long) {
            val waiter = Waiter(lock, condition)
            if (waiters.none { it.lock === lock && it.condition === condition }) {
                waiters.add(waiter)
            }
            // Wait until signaled by state change or advanceBy (bounded as a test safety net).
            condition.await(5, TimeUnit.SECONDS)
        }

        fun registerSink(sink: FakePcmAudioSink) {
            sinks.add(sink)
        }

        // Allow the output thread to refill the track between playback ticks.
        fun playFor(durationMs: Long) {
            var remaining = durationMs
            while (remaining > 0L) {
                val step = minOf(remaining, 50L)
                awaitUntil {
                    val sink = sinks.lastOrNull() ?: return@awaitUntil false
                    val played = sink.playbackHeadFrames() * PCM16_BYTES_PER_FRAME
                    sink.isPlaying && sink.writtenBytes - played >= Pcm16.msToBytes(step, sink.sampleRateHz)
                }
                advanceBy(step)
                remaining -= step
            }
        }

        fun advanceBy(deltaMs: Long) {
            require(deltaMs >= 0L)
            clockLock.withLock {
                currentMs += deltaMs
                for (sink in sinks) {
                    sink.onClockAdvanced(deltaMs)
                }
            }
            for (waiter in waiters) {
                waiter.lock.withLock {
                    waiter.condition.signalAll()
                }
            }
        }
    }

    private class FakePcmAudioSink(
        override val sampleRateHz: Int,
        override val bufferSizeBytes: Int,
        val muted: Boolean,
    ) : PcmAudioSink {
        private val lock = ReentrantLock()
        private var playing = false
        private var released = false
        private var totalBytesWritten = 0L
        private var headFrames = 0L
        private var frameRemainder = 0L
        private var underruns = 0
        private val writtenLog = ByteArrayOutputStream()

        @Volatile
        var stalled: Boolean = false

        @Volatile
        var failWriteWith: Int? = null

        val isReleased: Boolean get() = lock.withLock { released }
        val isPlaying: Boolean get() = lock.withLock { playing }
        val writtenBytes: Long get() = lock.withLock { totalBytesWritten }
        val writtenSamples: ShortArray
            get() = lock.withLock {
                val raw = writtenLog.toByteArray()
                val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                ShortArray(raw.size / PCM16_BYTES_PER_FRAME) { buf.short }
            }

        override fun write(data: ByteArray, offset: Int, sizeInBytes: Int): Int = lock.withLock {
            if (released) return -3
            failWriteWith?.let { return it }
            val unplayedBytes = (totalBytesWritten - headFrames * PCM16_BYTES_PER_FRAME).coerceAtLeast(0L)
            val freeBytes = Pcm16.alignToFrameBytes((bufferSizeBytes - unplayedBytes.toInt()).coerceAtLeast(0))
            if (freeBytes <= 0) return 0
            val toWrite = minOf(Pcm16.alignToFrameBytes(sizeInBytes), freeBytes)
            if (toWrite <= 0) return 0
            writtenLog.write(data, offset, toWrite)
            totalBytesWritten += toWrite.toLong()
            toWrite
        }

        override fun play() = lock.withLock {
            if (!released) playing = true
        }

        override fun playbackHeadFrames(): Long = lock.withLock { headFrames }

        override fun underrunCount(): Int = lock.withLock { underruns }

        override fun release() = lock.withLock {
            released = true
            playing = false
        }

        fun onClockAdvanced(deltaMs: Long): Unit = lock.withLock {
            if (!playing || released || stalled || deltaMs <= 0L) return
            val numerator = deltaMs * sampleRateHz.toLong() + frameRemainder
            val deltaFrames = numerator / 1000L
            frameRemainder = numerator % 1000L
            val writtenFrames = totalBytesWritten / PCM16_BYTES_PER_FRAME
            if (headFrames + deltaFrames > writtenFrames) {
                headFrames = writtenFrames
                underruns++
            } else {
                headFrames += deltaFrames
            }
        }
    }

    private class FakeSinkFactory(
        private val clock: FakeStreamClock,
    ) : PcmAudioSinkFactory {
        val opened = CopyOnWriteArrayList<FakePcmAudioSink>()
        val failNextOpen = AtomicInteger(0)

        override fun open(sampleRateHz: Int, requestedBufferBytes: Int, muted: Boolean): PcmAudioSink {
            if (failNextOpen.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                throw IllegalStateException("simulated open failure")
            }
            val sink = FakePcmAudioSink(
                sampleRateHz = sampleRateHz,
                bufferSizeBytes = requestedBufferBytes.coerceAtLeast(PCM16_BYTES_PER_FRAME),
                muted = muted,
            )
            clock.registerSink(sink)
            opened.add(sink)
            return sink
        }
    }

    private class ControllableTtsEngine(
        override val namespace: String = "piper",
        private val voiceIds: List<String> = listOf("piper:en_US-lessac-medium", "piper:en_US-ryan-low"),
        private val nativeRateHz: Int = 10_000,
        private val defaultDurationMs: Long = 200L,
        private val handler: (suspend (text: String, voice: TtsVoice, speed: Float) -> SynthesizedAudio)? = null,
    ) : TtsEngine {
        data class Call(val text: String, val voice: TtsVoice, val speed: Float)

        val calls = CopyOnWriteArrayList<Call>()
        val activeCalls = AtomicInteger(0)
        val maxConcurrentCalls = AtomicInteger(0)

        override fun voices(): List<TtsVoice> =
            voiceIds.map { TtsVoice(id = it, engine = namespace) }

        override fun capabilities(): TtsCapabilities =
            TtsCapabilities(multiSpeaker = false, loadCostMb = 170, sampleRateHz = nativeRateHz)

        override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float): SynthesizedAudio {
            val nowActive = activeCalls.incrementAndGet()
            maxConcurrentCalls.accumulateAndGet(nowActive, ::maxOf)
            calls.add(Call(text, voice, speed))
            try {
                if (handler != null) {
                    return handler.invoke(text, voice, speed)
                }
                val frames = Pcm16.msToFrames(defaultDurationMs, nativeRateHz).toInt()
                return SynthesizedAudio(nativeRateHz, FloatArray(frames) { 0.5f })
            } finally {
                activeCalls.decrementAndGet()
            }
        }
    }

    private sealed interface Event {
        data class Start(val id: String) : Event
        data class Done(val id: String) : Event
        data class Error(val id: String) : Event
    }

    private class RecordingListener(
        private val onEventHook: ((Event) -> Unit)? = null,
    ) : StreamTtsListener {
        val events = CopyOnWriteArrayList<Event>()

        override fun onStart(utteranceId: String) = record(Event.Start(utteranceId))
        override fun onDone(utteranceId: String) = record(Event.Done(utteranceId))
        override fun onError(utteranceId: String) = record(Event.Error(utteranceId))

        private fun record(event: Event) {
            events.add(event)
            onEventHook?.invoke(event)
        }
    }

    private fun awaitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!predicate()) {
            if (System.nanoTime() >= deadline) {
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for condition")
            }
            Thread.sleep(2L)
        }
    }

    // -- voice discovery & validation ----------------------------------------

    @Test
    fun reportsFullNamespacedVoicesAndRejectsInvalidRequests() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val engine = ControllableTtsEngine(
            namespace = "kitten",
            voiceIds = listOf("kitten:2", "kitten:0", "kitten:1"),
        )
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        try {
            assertTrue(driver.isReady)
            assertEquals(setOf("kitten:0", "kitten:1", "kitten:2"), driver.offlineVoiceNames())
            assertEquals("kitten:0", driver.defaultVoiceName())

            // Rejects un-namespaced, unknown, blank text, blank id, and non-positive silence.
            assertFalse(driver.speak("Hi.", "0", 1.0f, 1.0f, "s0:1"))
            assertFalse(driver.speak("Hi.", "piper:lessac", 1.0f, 1.0f, "s0:1"))
            assertFalse(driver.speak("   ", "kitten:0", 1.0f, 1.0f, "s0:1"))
            assertFalse(driver.speak("Hi.", "kitten:0", 1.0f, 1.0f, ""))
            assertFalse(driver.playSilence(0L, "s0:1:p"))
            assertFalse(driver.playSilence(-10L, "s0:1:p"))
            assertFalse(driver.playSilence(250L, ""))
            assertTrue(engine.calls.isEmpty())
        } finally {
            driver.shutdown()
        }
        assertFalse(driver.isReady)
        assertTrue(driver.offlineVoiceNames().isEmpty())
        assertNull(driver.defaultVoiceName())
        assertFalse(driver.speak("Hi.", "kitten:0", 1.0f, 1.0f, "s0:2"))
        assertFalse(driver.playSilence(250L, "s0:2:p"))
        assertFalse(driver.stop())
        assertFalse(driver.rebind())
    }

    // -- bounded utterance requests (4 sentences + pauses + head) ------------

    @Test
    fun boundsQueuedUtterancesToFourSentencesPlusPausesAndHead() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val gate = CompletableDeferred<SynthesizedAudio>()
        val engine = ControllableTtsEngine(
            handler = { _, _, _ -> gate.await() },
        )
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        val voice = "piper:en_US-lessac-medium"
        try {
            // Fresh StreamCore plan: split head + 4 sentences + 4 pauses = 9 utterances.
            assertTrue(driver.speak("Head,", voice, 1.0f, 1.0f, "s0:1:h"))
            assertTrue(driver.speak("tail.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(driver.playSilence(250L, "s0:1:p"))
            assertTrue(driver.speak("Two.", voice, 1.0f, 1.0f, "s0:2"))
            assertTrue(driver.playSilence(250L, "s0:2:p"))
            assertTrue(driver.speak("Three.", voice, 1.0f, 1.0f, "s0:3"))
            assertTrue(driver.playSilence(250L, "s0:3:p"))
            assertTrue(driver.speak("Four.", voice, 1.0f, 1.0f, "s0:4"))
            assertTrue(driver.playSilence(250L, "s0:4:p"))

            // 10th utterance (and 6th speak) must be rejected immediately without blocking.
            assertFalse(driver.speak("Five.", voice, 1.0f, 1.0f, "s0:5"))
            assertFalse(driver.playSilence(250L, "s0:5:p"))

            // Only the first sentence has entered synthesis (serialized, no whole chapter).
            awaitUntil { engine.calls.size == 1 }
            assertEquals(1, engine.maxConcurrentCalls.get())
        } finally {
            gate.cancel()
            driver.shutdown()
        }
    }

    // -- bounded PCM output by time AND by bytes -----------------------------

    @Test
    fun capsBufferedBytesByTimeBoundForOversizedSentenceAndBackpressuresNext() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        // 10 kHz mono PCM16 = 20,000 bytes/sec. Time cap 200 ms = 4,000 bytes (< 64 KiB byte cap).
        val engine = ControllableTtsEngine(
            nativeRateHz = 10_000,
            defaultDurationMs = 500L, // 10,000 bytes > 4,000 byte cap
        )
        val config = NeuralStreamConfig(
            maxBufferedMs = 200L,
            maxBufferedBytes = 64 * 1024,
            trackBufferMs = 100L,
            chunkDurationMs = 20L,
        )
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
            config = config,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("Long one.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(driver.speak("Long two.", voice, 1.0f, 1.0f, "s0:2"))

            // Buffer fills to 4,000 bytes and stalls further chunking while playback head stays at 0.
            awaitUntil { sinks.opened.isNotEmpty() && driver.bufferedBytes == 4_000 }
            assertEquals(1, engine.calls.size)
            assertTrue(driver.bufferedBytes <= 4_000)
            assertTrue(listener.events.isEmpty())

            // Advance 100 ms: s0:1 starts, 2,000 bytes drain and refill up to cap; s0:2 still not started.
            clock.playFor(100L)
            awaitUntil { Event.Start("s0:1") in listener.events && driver.bufferedBytes == 4_000 }
            assertTrue(driver.bufferedBytes <= 4_000)
            assertEquals(1, engine.calls.size)

            // Advance another 300 ms (400 ms played of 500 ms s0:1): s0:1 finishes handoff, s0:2 synthesizes while s0:1 plays!
            clock.playFor(300L)
            awaitUntil { engine.calls.size == 2 }
            assertTrue(driver.bufferedBytes <= 4_000)
            assertFalse(Event.Done("s0:1") in listener.events)
            assertFalse(Event.Start("s0:2") in listener.events)

            // Advance 100 ms (500 ms exact): s0:1 finishes; s0:2 still not highlighted early.
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:1") in listener.events }
            assertFalse(Event.Start("s0:2") in listener.events)

            // Advance 50 ms into s0:2: s0:2 starts; finish s0:2.
            clock.playFor(50L)
            awaitUntil { Event.Start("s0:2") in listener.events }
            clock.playFor(450L)
            awaitUntil { Event.Done("s0:2") in listener.events }
            assertEquals(0, driver.bufferedBytes)
            assertEquals(1, engine.maxConcurrentCalls.get())
        } finally {
            driver.shutdown()
        }
    }

    @Test
    fun capsBufferedBytesByByteBoundWhenTighterThanTimeBound() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        // 48 kHz mono PCM16 = 96,000 bytes/sec. Time cap 4,000 ms = 384,000 bytes, byte cap = 4,000 bytes.
        val engine = ControllableTtsEngine(
            nativeRateHz = 48_000,
            defaultDurationMs = 250L, // 24,000 bytes
        )
        val config = NeuralStreamConfig(
            maxBufferedMs = 4_000L,
            maxBufferedBytes = 4_000,
            trackBufferMs = 100L,
            chunkDurationMs = 10L,
        )
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
            config = config,
        )
        try {
            assertTrue(driver.speak("High rate.", "piper:en_US-lessac-medium", 1.0f, 1.0f, "s0:1"))
            awaitUntil { sinks.opened.isNotEmpty() && driver.bufferedBytes == 4_000 }
            assertTrue(driver.bufferedBytes <= 4_000)
        } finally {
            driver.shutdown()
        }
    }

    // -- playback head boundaries, silence, and no early highlight -----------

    @Test
    fun firesStartAndDoneAsPlaybackHeadCrossesSpeechAndSilenceBoundaries() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val engine = ControllableTtsEngine(nativeRateHz = 10_000, defaultDurationMs = 200L)
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("One.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(driver.playSilence(150L, "s0:1:p"))
            assertTrue(driver.speak("Two.", voice, 1.0f, 1.0f, "s0:2"))

            // Wait until both speaks and silence are buffered in memory/sink (550 ms = 11,000 bytes).
            awaitUntil { driver.bufferedBytes == 11_000 }
            // Head is still at 0: zero callbacks fired despite everything being synthesized!
            assertTrue(listener.events.isEmpty())

            // Into s0:1 (100 ms of 200 ms): only s0:1 started.
            clock.playFor(100L)
            awaitUntil { Event.Start("s0:1") in listener.events }
            assertEquals(listOf(Event.Start("s0:1")), listener.events.toList())

            // Exact end of s0:1 (200 ms): s0:1 done, pause not yet started.
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:1") in listener.events }
            assertEquals(listOf(Event.Start("s0:1"), Event.Done("s0:1")), listener.events.toList())

            // Mid-pause (250 ms): pause started, s0:2 still not started (no early highlight!).
            clock.playFor(50L)
            awaitUntil { Event.Start("s0:1:p") in listener.events }
            assertFalse(Event.Start("s0:2") in listener.events)

            // End of pause (350 ms): pause done, s0:2 still not started at exact boundary.
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:1:p") in listener.events }
            assertFalse(Event.Start("s0:2") in listener.events)

            // Into s0:2 (360 ms): s0:2 starts; finish s0:2 (550 ms).
            clock.playFor(10L)
            awaitUntil { Event.Start("s0:2") in listener.events }
            clock.playFor(190L)
            awaitUntil { Event.Done("s0:2") in listener.events }

            assertEquals(
                listOf(
                    Event.Start("s0:1"),
                    Event.Done("s0:1"),
                    Event.Start("s0:1:p"),
                    Event.Done("s0:1:p"),
                    Event.Start("s0:2"),
                    Event.Done("s0:2"),
                ),
                listener.events.toList(),
            )

            // Verify written PCM: 2,000 non-zero frames, 1,500 zero frames (silence), 2,000 non-zero frames.
            val samples = sinks.opened.flatMap { it.writtenSamples.toList() }.toShortArray()
            assertEquals(5_500, samples.size)
            assertTrue(samples.sliceArray(0 until 2_000).all { it > 0 })
            assertTrue(samples.sliceArray(2_000 until 3_500).all { it == 0.toShort() })
            assertTrue(samples.sliceArray(3_500 until 5_500).all { it > 0 })
        } finally {
            driver.shutdown()
        }
    }

    // -- volume, speed clamping, and muted mode ------------------------------

    @Test
    fun appliesPerUtteranceVolumeClampsSpeedAndSilencesWhenMuted() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val engine = ControllableTtsEngine(
            nativeRateHz = 10_000,
            handler = { _, _, _ -> SynthesizedAudio(10_000, FloatArray(200) { 1.0f }) },
        )
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            muted = false,
            sinkFactory = sinks,
            clock = clock,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("Quiet.", voice, 0.1f, 0.25f, "s0:1"))
            assertTrue(driver.speak("Loud.", voice, 5.0f, 1.0f, "s0:2"))
            awaitUntil { driver.bufferedBytes == 800 }
            clock.playFor(40L)
            awaitUntil { Event.Done("s0:2") in listener.events }

            assertEquals(MIN_TTS_SPEED, engine.calls[0].speed, 0.0001f)
            assertEquals(MAX_TTS_SPEED, engine.calls[1].speed, 0.0001f)

            val samples = sinks.opened.flatMap { it.writtenSamples.toList() }.toShortArray()
            assertEquals(400, samples.size)
            assertEquals((32767f * 0.25f).toInt().toShort(), samples[0])
            assertEquals(32767.toShort(), samples[200])
            assertTrue(sinks.opened.all { !it.muted })
        } finally {
            driver.shutdown()
        }

        // Muted driver passes muted=true to sink and writes all-zero PCM frames.
        val mutedClock = FakeStreamClock()
        val mutedSinks = FakeSinkFactory(mutedClock)
        val mutedListener = RecordingListener()
        val mutedDriver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            muted = true,
            sinkFactory = mutedSinks,
            clock = mutedClock,
        )
        mutedDriver.setListener(mutedListener)
        try {
            assertTrue(mutedDriver.speak("Silent.", voice, 1.0f, 1.0f, "s0:1"))
            awaitUntil { mutedDriver.bufferedBytes == 400 }
            mutedClock.playFor(20L)
            awaitUntil { Event.Done("s0:1") in mutedListener.events }
            val sink = mutedSinks.opened.single()
            assertTrue(sink.muted)
            assertTrue(sink.writtenSamples.all { it == 0.toShort() })
        } finally {
            mutedDriver.shutdown()
        }
    }

    // -- slow generation, underruns, and cumulative underrunCount ------------

    @Test
    fun recoversFromSlowSynthesisAndAccumulatesUnderrunsAcrossReleasedTracks() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val slowGate = CompletableDeferred<SynthesizedAudio>()
        val engine = ControllableTtsEngine(
            nativeRateHz = 10_000,
            handler = { text, _, _ ->
                if (text == "Slow.") slowGate.await()
                else SynthesizedAudio(10_000, FloatArray(1_000) { 0.4f }) // 100 ms
            },
        )
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("Fast.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(driver.speak("Slow.", voice, 1.0f, 1.0f, "s0:2"))

            // Wait for s0:1 buffered and s0:2 actively synthesizing in parallel.
            awaitUntil { engine.calls.size == 2 && sinks.opened.singleOrNull()?.writtenBytes == 2_000L && sinks.opened[0].isPlaying }

            // Advance past s0:1 (100 ms) while s0:2 is still blocked: triggers underrun on track 1.
            clock.advanceBy(150L)
            awaitUntil { Event.Done("s0:1") in listener.events }
            assertEquals(1, driver.underrunCount)
            assertFalse(Event.Start("s0:2") in listener.events)

            // Deliver s0:2 late: resumes cleanly on the same track.
            slowGate.complete(SynthesizedAudio(10_000, FloatArray(1_000) { 0.4f }))
            awaitUntil { sinks.opened[0].writtenBytes == 4_000L }
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:2") in listener.events }

            // Stop releases track 1; underrunCount must remain 1 (cumulative!).
            assertTrue(driver.stop())
            awaitUntil { sinks.opened[0].isReleased }
            assertEquals(1, driver.underrunCount)

            // Open track 2 and cause another underrun; cumulative count must reach 2.
            assertTrue(driver.speak("Track two.", voice, 1.0f, 1.0f, "s1:3"))
            awaitUntil { sinks.opened.size == 2 && sinks.opened[1].isPlaying && sinks.opened[1].writtenBytes == 2_000L }
            clock.advanceBy(150L)
            awaitUntil { Event.Done("s1:3") in listener.events }
            assertEquals(2, driver.underrunCount)
        } finally {
            driver.shutdown()
        }
        awaitUntil { sinks.opened.all { it.isReleased } }
        assertEquals(2, driver.underrunCount)
    }

    // -- errors, rate mismatch, synthesis stall, sink error & playback stall --

    @Test
    fun ordersSynthesisErrorAfterPriorAudioAndRecoversOnNextUtterance() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val engine = ControllableTtsEngine(
            nativeRateHz = 10_000,
            handler = { text, _, _ ->
                when (text) {
                    "Boom." -> throw IllegalStateException("native failure")
                    "Empty." -> SynthesizedAudio(10_000, FloatArray(0))
                    "WrongRate." -> SynthesizedAudio(22_050, FloatArray(1_000) { 0.2f })
                    else -> SynthesizedAudio(10_000, FloatArray(1_000) { 0.5f })
                }
            },
        )
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("Good1.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(driver.speak("Boom.", voice, 1.0f, 1.0f, "s0:2"))
            assertTrue(driver.speak("Empty.", voice, 1.0f, 1.0f, "s0:3"))
            assertTrue(driver.speak("WrongRate.", voice, 1.0f, 1.0f, "s0:4"))
            assertTrue(driver.speak("Good5.", voice, 1.0f, 1.0f, "s0:5"))

            awaitUntil { engine.calls.size == 5 }
            // Advance halfway through Good1: errors for s0:2..s0:4 must NOT fire before Good1 finishes!
            clock.playFor(50L)
            awaitUntil { Event.Start("s0:1") in listener.events }
            assertEquals(listOf(Event.Start("s0:1")), listener.events.toList())

            // Finish Good1: Done(s0:1), then Error(s0:2, s0:3, s0:4), then Good5 plays!
            clock.playFor(50L)
            awaitUntil { Event.Error("s0:4") in listener.events }
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:5") in listener.events }

            assertEquals(
                listOf(
                    Event.Start("s0:1"),
                    Event.Done("s0:1"),
                    Event.Error("s0:2"),
                    Event.Error("s0:3"),
                    Event.Error("s0:4"),
                    Event.Start("s0:5"),
                    Event.Done("s0:5"),
                ),
                listener.events.toList(),
            )
        } finally {
            driver.shutdown()
        }
    }

    @Test
    fun timesOutUninterruptibleNativeStallDiscardsLateAudioAndContinues() {
        exerciseNativeStall(seek = false)
    }

    @Test
    fun seekWhileNativeIsStuckTimesOutTheNewRequestWithoutRevivingTheOldOne() {
        exerciseNativeStall(seek = true)
    }

    private fun exerciseNativeStall(seek: Boolean) {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val nativeBlock = CountDownLatch(1)
        val enteredStall = CountDownLatch(1)
        val engine = ControllableTtsEngine(
            nativeRateHz = 10_000,
            handler = { text, _, _ ->
                if (text == "Stall.") {
                    enteredStall.countDown()
                    // Simulate uninterruptible native call that ignores thread interruption.
                    var done = false
                    while (!done) {
                        try {
                            nativeBlock.await()
                            done = true
                        } catch (_: InterruptedException) {
                        }
                    }
                    SynthesizedAudio(10_000, FloatArray(1_000) { 0.9f })
                } else {
                    SynthesizedAudio(10_000, FloatArray(1_000) { 0.25f })
                }
            },
        )
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
            config = NeuralStreamConfig(synthesisTimeoutMs = 500L),
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("Stall.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(enteredStall.await(3, TimeUnit.SECONDS))
            if (seek) {
                assertTrue(driver.stop())
                assertTrue(driver.speak("Seek.", voice, 1.0f, 1.0f, "s1:1"))
            }
            assertTrue(driver.speak("After.", voice, 1.0f, 1.0f, "s0:2"))

            val failed = Event.Error(if (seek) "s1:1" else "s0:1")
            clock.advanceBy(500L)
            awaitUntil { failed in listener.events }
            assertTrue(sinks.opened.isEmpty())

            // Unblock the stalled native call late: its stale audio (0.9f) must be discarded and s0:2 (0.25f) played.
            nativeBlock.countDown()
            awaitUntil { sinks.opened.size == 1 && sinks.opened[0].isPlaying }
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:2") in listener.events }

            assertEquals(
                listOf(failed, Event.Start("s0:2"), Event.Done("s0:2")),
                listener.events.toList(),
            )
            val expectedSample = (32767f * 0.25f).toInt().toShort()
            assertTrue(sinks.opened[0].writtenSamples.all { it == expectedSample })
        } finally {
            nativeBlock.countDown()
            driver.shutdown()
        }
    }

    @Test
    fun recoversFromSinkWriteErrorAndPlaybackHeadStall() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val engine = ControllableTtsEngine(nativeRateHz = 10_000, defaultDurationMs = 100L)
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
            config = NeuralStreamConfig(trackBufferMs = 100L, playbackStallTimeoutMs = 300L),
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            // 1. Playback head stall: sink stops advancing while unplayed audio sits in track.
            assertTrue(driver.speak("StalledTrack.", voice, 1.0f, 1.0f, "s0:1"))
            clock.playFor(10L)
            awaitUntil { Event.Start("s0:1") in listener.events }
            sinks.opened[0].stalled = true
            clock.advanceBy(300L)
            awaitUntil { Event.Error("s0:1") in listener.events && sinks.opened[0].isReleased }

            // Fill the replacement track before failing the next write.
            assertTrue(driver.speak("Recovered.", voice, 1.0f, 1.0f, "s0:2"))
            assertTrue(driver.speak("DeadTrack.", voice, 1.0f, 1.0f, "s0:3"))
            awaitUntil { sinks.opened.size == 2 && sinks.opened[1].writtenBytes == 2_000L && driver.bufferedBytes == 4_000 }
            // Track buffer is 100 ms (2,000 B), so s0:3 is still queued behind s0:2.
            sinks.opened[1].failWriteWith = -6 // ERROR_DEAD_OBJECT
            clock.playFor(50L)
            awaitUntil { Event.Error("s0:3") in listener.events && sinks.opened[1].isReleased }
        } finally {
            driver.shutdown()
        }
    }

    @Test
    fun reusesSinkForSilenceAndSpeechAfterNaturalCompletion() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val engine = ControllableTtsEngine(nativeRateHz = 10_000, defaultDurationMs = 100L)
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("Final.", voice, 1.0f, 1.0f, "s0:1"))
            clock.playFor(100L)
            awaitUntil { Event.Done("s0:1") in listener.events }

            assertTrue(driver.playSilence(200L, "s0:pause"))
            assertTrue(driver.speak("Next.", voice, 1.0f, 1.0f, "s0:2"))

            clock.playFor(200L)
            awaitUntil { Event.Done("s0:pause") in listener.events }
            assertFalse(Event.Start("s0:2") in listener.events)

            clock.playFor(100L)
            awaitUntil { Event.Done("s0:2") in listener.events }
            assertEquals(1, sinks.opened.size)
            assertFalse(sinks.opened.single().isReleased)
            assertEquals(
                listOf(
                    Event.Start("s0:1"),
                    Event.Done("s0:1"),
                    Event.Start("s0:pause"),
                    Event.Done("s0:pause"),
                    Event.Start("s0:2"),
                    Event.Done("s0:2"),
                ),
                listener.events.toList(),
            )
        } finally {
            driver.shutdown()
        }
    }

    // -- abort on stop / seek / rebind without stale audio or callbacks ------

    @Test
    fun stopAndSeekDiscardStaleSynthesisWithoutBlockingOrLeakingAudio() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val oldStarted = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val engine = ControllableTtsEngine(
            nativeRateHz = 10_000,
            handler = { text, _, _ ->
                if (text == "Stale.") {
                    oldStarted.countDown()
                    // Ignore cancellation/interruption to model JNI generate finishing after stop().
                    var done = false
                    while (!done) {
                        try {
                            oldRelease.await()
                            done = true
                        } catch (_: InterruptedException) {
                        }
                    }
                    SynthesizedAudio(10_000, FloatArray(1_000) { 0.9f })
                } else {
                    SynthesizedAudio(10_000, FloatArray(1_000) { 0.2f })
                }
            },
        )
        val listener = RecordingListener()
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
        )
        driver.setListener(listener)
        val voice = "piper:en_US-lessac-medium"
        try {
            assertTrue(driver.speak("First.", voice, 1.0f, 1.0f, "s0:1"))
            assertTrue(driver.speak("Stale.", voice, 1.0f, 1.0f, "s0:2"))
            awaitUntil { sinks.opened.size == 1 && sinks.opened[0].isPlaying }
            assertTrue(oldStarted.await(3, TimeUnit.SECONDS))

            // Start playing s0:1 halfway, then stop and seek immediately while s0:2 is stuck in JNI.
            clock.playFor(50L)
            awaitUntil { Event.Start("s0:1") in listener.events }

            assertTrue(driver.stop())
            assertEquals(0, driver.bufferedBytes)
            assertTrue(driver.speak("Sought.", voice, 1.0f, 1.0f, "s1:5"))
            awaitUntil { sinks.opened[0].isReleased }

            // Let stale JNI call finish: its 0.9f audio must be discarded, and s1:5 (0.2f) plays on a new sink.
            oldRelease.countDown()
            awaitUntil { sinks.opened.size == 2 && sinks.opened[1].isPlaying }
            clock.playFor(100L)
            awaitUntil { Event.Done("s1:5") in listener.events }

            assertFalse(Event.Done("s0:1") in listener.events)
            assertFalse(Event.Start("s0:2") in listener.events)
            assertFalse(Event.Done("s0:2") in listener.events)
            assertTrue(Event.Start("s1:5") in listener.events)
            assertTrue(Event.Done("s1:5") in listener.events)
            val soughtSample = (32767f * 0.2f).toInt().toShort()
            assertTrue(sinks.opened[1].writtenSamples.all { it == soughtSample })

            // Rebind drops the current sink and allows a fresh stream cleanly.
            assertTrue(driver.rebind())
            awaitUntil { sinks.opened[1].isReleased }
            assertEquals(0, driver.bufferedBytes)
        } finally {
            oldRelease.countDown()
            driver.shutdown()
        }
    }

    // -- shutdown lifecycle: non-blocking, off-main, release once ------------

    @Test
    fun shutdownDoesNotBlockCallerAndReleasesEngineOnceOffMain() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val synthEntered = CountDownLatch(1)
        val synthHold = CountDownLatch(1)
        val engine = ControllableTtsEngine(
            handler = { _, _, _ ->
                synthEntered.countDown()
                var done = false
                while (!done) {
                    try {
                        synthHold.await()
                        done = true
                    } catch (_: InterruptedException) {
                    }
                }
                SynthesizedAudio(10_000, FloatArray(100) { 0.5f })
            },
        )
        val releaseCalls = AtomicInteger(0)
        val releaseThread = AtomicReference<Thread>()
        val releaseDone = CountDownLatch(1)
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {
                releaseCalls.incrementAndGet()
                releaseThread.set(Thread.currentThread())
                releaseDone.countDown()
            },
            sinkFactory = sinks,
            clock = clock,
        )

        assertTrue(driver.speak("Blocked.", "piper:en_US-lessac-medium", 1.0f, 1.0f, "s0:1"))
        assertTrue(synthEntered.await(3, TimeUnit.SECONDS))

        // shutdown() returns immediately even though synthesis is still blocked, and is idempotent.
        val callerThread = Thread.currentThread()
        driver.shutdown()
        driver.shutdown()
        driver.shutdown()

        assertTrue(releaseDone.await(3, TimeUnit.SECONDS))
        assertEquals(1, releaseCalls.get())
        assertNotEquals(callerThread, releaseThread.get())
        assertFalse(driver.isReady)
        assertEquals(0, driver.bufferedBytes)

        synthHold.countDown()
    }

    // -- end-to-end StreamCore integration over a multi-sentence chapter -----

    @Test
    fun streamsTenSentenceChapterThroughStreamCoreWithBoundedLookahead() {
        val clock = FakeStreamClock()
        val sinks = FakeSinkFactory(clock)
        val longFirst = "The rain fell steadily across the wide stone courtyard, " +
            "drumming against the iron gates, while lanterns flickered along the outer wall."
        val sentences = listOf(StreamSentence(1, longFirst, TtsRole.Narrator)) +
            (2..10).map { sid ->
                StreamSentence(
                    sid = sid,
                    text = "Sentence number $sid.",
                    role = if (sid % 2 == 0) TtsRole.Dialogue else TtsRole.Narrator,
                )
            }
        val pauses = mapOf(1 to 250L, 4 to 300L, 7 to 250L)
        val core = StreamCore(sentences, pausesAfterSid = pauses)
        val voiceByRole = mapOf(
            TtsRole.Narrator to "piper:en_US-lessac-medium",
            TtsRole.Dialogue to "piper:en_US-ryan-low",
        )
        val engine = ControllableTtsEngine(nativeRateHz = 10_000, defaultDurationMs = 150L)
        val config = NeuralStreamConfig(
            maxBufferedMs = 300L, // 6,000 bytes cap
            maxBufferedBytes = 64 * 1024,
            trackBufferMs = 100L,
            chunkDurationMs = 20L,
        )
        val driver = NeuralStreamDriver(
            engine = engine,
            releaseEngine = {},
            sinkFactory = sinks,
            clock = clock,
            config = config,
        )

        val coreLock = ReentrantLock()
        fun feedPlan(plan: List<StreamUtterance>) {
            for (u in plan) {
                when (u) {
                    is SpeakUtterance -> assertTrue(
                        "Expected speak ${u.id} accepted",
                        driver.speak(u.text, voiceByRole.getValue(u.role), 1.0f, u.volume, u.id),
                    )
                    is PauseUtterance -> assertTrue(
                        "Expected pause ${u.id} accepted",
                        driver.playSilence(u.durationMs, u.id),
                    )
                }
            }
        }

        val observedSids = CopyOnWriteArrayList<Int>()
        driver.setListener(object : StreamTtsListener {
            override fun onStart(utteranceId: String) {
                coreLock.withLock {
                    core.onStart(utteranceId)?.let { observedSids.add(it) }
                }
            }

            override fun onDone(utteranceId: String) {
                coreLock.withLock {
                    feedPlan(core.onDone(utteranceId))
                }
            }

            override fun onError(utteranceId: String) {
                coreLock.withLock {
                    feedPlan(core.onError(utteranceId))
                }
            }
        })

        try {
            coreLock.withLock { feedPlan(core.start(1)) }
            // Wait for initial bounded buffer fill: whole chapter (11 speaks) must NOT be synthesized upfront.
            awaitUntil { sinks.opened.isNotEmpty() && driver.bufferedBytes == 6_000 }
            assertTrue("Whole chapter must not synthesize upfront", engine.calls.size <= 3)

            // Step virtual clock until StreamCore reaches Done, checking bufferedBytes bound every tick.
            var steps = 0
            while (coreLock.withLock { core.status } != StreamCore.Status.Done && steps < 400) {
                assertTrue("bufferedBytes exceeded cap: ${driver.bufferedBytes}", driver.bufferedBytes <= 6_000)
                clock.advanceBy(25L)
                Thread.sleep(2L)
                steps++
            }

            assertEquals(StreamCore.Status.Done, coreLock.withLock { core.status })
            assertEquals(10, coreLock.withLock { core.currentSid })
            // First sentence was split (head + tail emit sid 1 twice), then sids 2..10 in exact order.
            assertEquals(listOf(1, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10), observedSids.toList())
            assertEquals(0, driver.bufferedBytes)
            assertEquals(1, engine.maxConcurrentCalls.get())
        } finally {
            driver.shutdown()
        }
    }
}
