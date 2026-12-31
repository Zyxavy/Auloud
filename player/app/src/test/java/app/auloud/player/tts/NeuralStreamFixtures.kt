package app.auloud.player.tts

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private data class Waiter(val lock: ReentrantLock, val condition: Condition)

internal class FakeStreamClock : StreamClock {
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

internal class FakePcmAudioSink(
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

internal class FakeSinkFactory(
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

internal class ControllableTtsEngine(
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

internal sealed interface Event {
    data class Start(val id: String) : Event
    data class Done(val id: String) : Event
    data class Error(val id: String, val failure: StreamFailure = StreamFailure.Transient) : Event
}

internal class RecordingListener(
    private val onEventHook: ((Event) -> Unit)? = null,
) : StreamTtsListener {
    val events = CopyOnWriteArrayList<Event>()

    override fun onStart(utteranceId: String) = record(Event.Start(utteranceId))
    override fun onDone(utteranceId: String) = record(Event.Done(utteranceId))
    override fun onError(utteranceId: String, failure: StreamFailure) = record(Event.Error(utteranceId, failure))

    private fun record(event: Event) {
        events.add(event)
        onEventHook?.invoke(event)
    }
}

internal fun awaitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (!predicate()) {
        if (System.nanoTime() >= deadline) {
            throw AssertionError("Timed out after ${timeoutMs}ms waiting for condition")
        }
        Thread.sleep(2L)
    }
}
