package app.auloud.player.tts

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

/**
 * Monotonic clock and condition-wait seam for [NeuralStreamDriver].
 *
 * Production uses [SystemStreamClock] (`System.nanoTime`, API 1+ safe).
 * JVM tests inject a fake clock for deterministic playback-head and timeout tests.
 */
internal interface StreamClock {
    fun nowMs(): Long

    /**
     * Release [lock] and wait on [condition] until signaled or [timeoutMs]
     * elapses on this clock. Caller must hold [lock].
     */
    fun await(lock: ReentrantLock, condition: Condition, timeoutMs: Long)
}

internal object SystemStreamClock : StreamClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L

    override fun await(lock: ReentrantLock, condition: Condition, timeoutMs: Long) {
        if (timeoutMs > 0L) {
            condition.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }
}

/**
 * Bounds and timeouts for [NeuralStreamDriver].
 *
 * Defaults match [StreamPlanner.QUEUE_AHEAD] (4 sentences plus pauses and a
 * split first-sentence head = 9 utterances) and cap in-flight PCM output by
 * both duration (4 s) and bytes (256 KiB).
 */
internal data class NeuralStreamConfig(
    val maxQueuedSpeaks: Int = StreamPlanner.QUEUE_AHEAD + 1,
    val maxQueuedPauses: Int = StreamPlanner.QUEUE_AHEAD + 1,
    val maxQueuedUtterances: Int = StreamPlanner.QUEUE_AHEAD * 2 + 1,
    val maxBufferedMs: Long = 4_000L,
    val maxBufferedBytes: Int = 256 * 1024,
    val trackBufferMs: Long = 120L,
    val chunkDurationMs: Long = 20L,
    val pollIntervalMs: Long = 15L,
    val synthesisTimeoutMs: Long = RENDER_TIMEOUT_MS,
    val playbackStallTimeoutMs: Long = 5_000L,
) {
    init {
        require(maxQueuedSpeaks > 0) { "maxQueuedSpeaks must be positive" }
        require(maxQueuedPauses > 0) { "maxQueuedPauses must be positive" }
        require(maxQueuedUtterances > 0) { "maxQueuedUtterances must be positive" }
        require(maxBufferedMs > 0L) { "maxBufferedMs must be positive" }
        require(maxBufferedBytes >= PCM16_BYTES_PER_FRAME) {
            "maxBufferedBytes must hold at least one frame"
        }
        require(trackBufferMs > 0L) { "trackBufferMs must be positive" }
        require(chunkDurationMs > 0L) { "chunkDurationMs must be positive" }
        require(pollIntervalMs > 0L) { "pollIntervalMs must be positive" }
        require(synthesisTimeoutMs > 0L) { "synthesisTimeoutMs must be positive" }
        require(playbackStallTimeoutMs > 0L) { "playbackStallTimeoutMs must be positive" }
    }
}

/**
 * Bounded live-streaming [StreamTtsDriver] backed by a dedicated per-chapter
 * [TtsEngine] and a streaming [PcmAudioSink].
 *
 * Voices are addressed by full namespaced id (`engine:local`) from
 * `engine.voices()`. One serialized synthesis worker produces at most one
 * in-flight sentence at a time and chunks PCM-16 into a bounded output queue
 * capped by both [NeuralStreamConfig.maxBufferedMs] and
 * [NeuralStreamConfig.maxBufferedBytes]. A dedicated playback loop writes
 * chunks to the streaming sink and fires `onStart`/`onDone`/`onError` only as
 * the playback head crosses utterance boundaries (no early highlight).
 *
 * Main-thread calls never block on synthesis, sink I/O, or engine release.
 * [StreamPlayer] already posts listener callbacks to the main looper, so this
 * driver invokes [StreamTtsListener] directly from the playback loop without
 * adding a second handler hop.
 */
internal class NeuralStreamDriver(
    private val engine: TtsEngine,
    private val releaseEngine: () -> Unit,
    private val muted: Boolean = false,
    private val sinkFactory: PcmAudioSinkFactory = AndroidPcmAudioSinkFactory,
    private val clock: StreamClock = SystemStreamClock,
    private val config: NeuralStreamConfig = NeuralStreamConfig(),
    private val releaseExecutor: (() -> Unit) -> Unit = { block ->
        releaseOffMain("neural-tts-release", block)
    },
) : StreamTtsDriver {

    private sealed interface QueuedRequest {
        val generation: Long
        val utteranceId: String

        data class Speak(
            override val generation: Long,
            override val utteranceId: String,
            val text: String,
            val voice: TtsVoice,
            val speed: Float,
            val volume: Float,
        ) : QueuedRequest

        data class Silence(
            override val generation: Long,
            override val utteranceId: String,
            val durationMs: Long,
        ) : QueuedRequest
    }

    private class ActiveSynth(
        val generation: Long,
        val utteranceId: String,
        val isSpeak: Boolean,
        val startedAtMs: Long,
        var synthesisFinished: Boolean = false,
        var handoffStarted: Boolean = false,
        var timedOut: Boolean = false,
    )

    private class PcmChunk(
        val generation: Long,
        val outputEpoch: Long,
        val bytes: ByteArray,
        var offset: Int,
        val end: Int,
    ) {
        val remaining: Int get() = end - offset
    }

    private class UtteranceSegment(
        val generation: Long,
        val utteranceId: String,
        val startFrame: Long,
        var endFrame: Long?,
        val isSpeak: Boolean,
        val isError: Boolean = false,
        var startedEmitted: Boolean = false,
        var doneEmitted: Boolean = false,
    )

    private enum class CallbackKind { Start, Done, Error }

    private data class CallbackEvent(
        val generation: Long,
        val utteranceId: String,
        val kind: CallbackKind,
    )

    private data class PlaybackSnapshot(
        val shutDown: Boolean,
        val generation: Long,
        val outputEpoch: Long,
        val sampleRateHz: Int?,
    )

    private val lock = ReentrantLock()
    private val stateChanged: Condition = lock.newCondition()
    private val metricsLock = ReentrantLock()
    private val releasedOnce = AtomicBoolean(false)

    @Volatile
    private var ready: Boolean = true

    @Volatile
    private var listener: StreamTtsListener? = null

    private var shutDown = false
    private var generation = 0L
    private var outputEpoch = 0L
    private var streamSampleRateHz: Int? = null
    private var workersStarted = false
    private var synthThread: Thread? = null
    private var playbackThread: Thread? = null
    private var activeSynthJob: Job? = null
    private var inFlightSynth: ActiveSynth? = null
    private var lastStallEscalationMs = 0L

    private val requestQueue = ArrayDeque<QueuedRequest>()
    private val pcmQueue = ArrayDeque<PcmChunk>()
    private val segments = ArrayDeque<UtteranceSegment>()
    private var queuedPcmBytes = 0
    private var sinkUnplayedBytes = 0
    private var plannedFramesForGen = 0L

    private var retiredUnderruns = 0
    private var activeSinkForMetrics: PcmAudioSink? = null

    override val isReady: Boolean
        get() = ready

    /** Cumulative underruns across active and previously released sinks. */
    internal val underrunCount: Int
        get() = metricsLock.withLock {
            retiredUnderruns + (activeSinkForMetrics?.let { runCatching { it.underrunCount() }.getOrDefault(0) } ?: 0)
        }

    /**
     * In-flight PCM output bytes (queued output chunks plus unplayed bytes
     * inside the active sink), excluding the single unavoidable sentence
     * returned by the synthesis engine.
     */
    internal val bufferedBytes: Int
        get() = lock.withLock { bufferedBytesLocked() }

    override fun offlineVoiceNames(): Set<String> {
        if (!ready) return emptySet()
        return try {
            engine.voices().map { it.id }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    override fun defaultVoiceName(): String? {
        if (!ready) return null
        return try {
            engine.voices().minByOrNull { it.id }?.id
        } catch (_: Exception) {
            null
        }
    }

    override fun setListener(listener: StreamTtsListener?) {
        this.listener = listener
    }

    override fun speak(
        text: String,
        systemVoiceName: String,
        speechRate: Float,
        volume: Float,
        utteranceId: String,
    ): Boolean {
        if (!ready || text.isBlank() || systemVoiceName.isBlank() || utteranceId.isBlank()) {
            return false
        }
        val voice = resolveVoice(systemVoiceName) ?: return false
        val safeSpeed = clampTtsSpeed(speechRate)
        val safeVolume = if (volume.isFinite()) volume.coerceIn(0.0f, 1.0f) else 1.0f
        return lock.withLock {
            if (shutDown) return false
            if (!hasRequestCapacityLocked(isSpeak = true)) return false
            requestQueue.addLast(
                QueuedRequest.Speak(
                    generation = generation,
                    utteranceId = utteranceId,
                    text = text,
                    voice = voice,
                    speed = safeSpeed,
                    volume = safeVolume,
                )
            )
            ensureWorkersStartedLocked()
            stateChanged.signalAll()
            true
        }
    }

    override fun playSilence(durationMs: Long, utteranceId: String): Boolean {
        if (!ready || durationMs <= 0L || utteranceId.isBlank()) {
            return false
        }
        return lock.withLock {
            if (shutDown) return false
            if (!hasRequestCapacityLocked(isSpeak = false)) return false
            requestQueue.addLast(
                QueuedRequest.Silence(
                    generation = generation,
                    utteranceId = utteranceId,
                    durationMs = durationMs,
                )
            )
            ensureWorkersStartedLocked()
            stateChanged.signalAll()
            true
        }
    }

    override fun stop(): Boolean = resetStream(clearSampleRate = false)

    override fun rebind(): Boolean = resetStream(clearSampleRate = true)

    override fun shutdown() {
        var jobToCancel: Job? = null
        var synthToInterrupt: Thread? = null
        var shouldRelease = false
        lock.withLock {
            if (shutDown) return
            shutDown = true
            ready = false
            listener = null
            generation++
            outputEpoch++
            streamSampleRateHz = null
            requestQueue.clear()
            pcmQueue.clear()
            segments.clear()
            queuedPcmBytes = 0
            sinkUnplayedBytes = 0
            plannedFramesForGen = 0L
            jobToCancel = activeSynthJob
            synthToInterrupt = synthThread
            shouldRelease = releasedOnce.compareAndSet(false, true)
            stateChanged.signalAll()
        }
        jobToCancel?.cancel()
        synthToInterrupt?.interrupt()
        if (shouldRelease) {
            releaseExecutor {
                runCatching { releaseEngine() }
            }
        }
    }

    private fun resetStream(clearSampleRate: Boolean): Boolean {
        var jobToCancel: Job? = null
        val ok = lock.withLock {
            if (shutDown) return false
            generation++
            outputEpoch++
            lastStallEscalationMs = clock.nowMs()
            if (clearSampleRate) {
                streamSampleRateHz = null
            }
            requestQueue.clear()
            pcmQueue.clear()
            segments.clear()
            queuedPcmBytes = 0
            sinkUnplayedBytes = 0
            plannedFramesForGen = 0L
            jobToCancel = activeSynthJob
            stateChanged.signalAll()
            true
        }
        jobToCancel?.cancel()
        return ok
    }

    private fun resolveVoice(voiceId: String): TtsVoice? =
        try {
            engine.voices().firstOrNull { it.id == voiceId }
        } catch (_: Exception) {
            null
        }

    private fun resolveFallbackSampleRate(): Int =
        try {
            engine.capabilities().sampleRateHz
        } catch (_: Exception) {
            0
        }

    private fun effectiveBufferCapBytes(sampleRateHz: Int): Int {
        val timeCap = Pcm16.msToBytes(config.maxBufferedMs, sampleRateHz)
        val rawCap = minOf(config.maxBufferedBytes, timeCap)
        return Pcm16.alignToFrameBytes(rawCap).coerceAtLeast(PCM16_BYTES_PER_FRAME)
    }

    private fun bufferedBytesLocked(): Int = (queuedPcmBytes + sinkUnplayedBytes).coerceAtLeast(0)

    private fun hasRequestCapacityLocked(isSpeak: Boolean): Boolean {
        val active = inFlightSynth?.takeIf {
            it.generation == generation && !it.handoffStarted && !it.timedOut
        }
        var speaks = 0
        var pauses = 0
        for (req in requestQueue) {
            if (req.generation != generation) continue
            if (req is QueuedRequest.Speak) speaks++ else pauses++
        }
        if (active != null) {
            if (active.isSpeak) speaks++ else pauses++
        }
        for (seg in segments) {
            if (seg.generation != generation || seg.doneEmitted) continue
            if (seg.isSpeak) speaks++ else pauses++
        }
        val total = speaks + pauses
        if (total >= config.maxQueuedUtterances) return false
        return if (isSpeak) {
            speaks < config.maxQueuedSpeaks
        } else {
            pauses < config.maxQueuedPauses
        }
    }

    private fun enqueueErrorSegmentLocked(gen: Long, utteranceId: String, isSpeak: Boolean) {
        if (shutDown || generation != gen) return
        segments.addLast(
            UtteranceSegment(
                generation = gen,
                utteranceId = utteranceId,
                startFrame = plannedFramesForGen,
                endFrame = plannedFramesForGen,
                isSpeak = isSpeak,
                isError = true,
            )
        )
    }

    private fun ensureWorkersStartedLocked() {
        if (workersStarted || shutDown) return
        workersStarted = true
        synthThread = thread(name = "neural-tts-synth", isDaemon = true) { runSynthLoop() }
        playbackThread = thread(name = "neural-tts-play", isDaemon = true) { runPlaybackLoop() }
    }

    // -- synthesis worker (single serialized actor) ---------------------------

    private fun runSynthLoop() {
        while (true) {
            Thread.interrupted()
            val req = nextRequestOrExit() ?: return
            when (req) {
                is QueuedRequest.Speak -> handleSpeak(req)
                is QueuedRequest.Silence -> handleSilence(req)
            }
        }
    }

    private fun nextRequestOrExit(): QueuedRequest? = lock.withLock {
        while (!shutDown) {
            val next = requestQueue.firstOrNull()
            if (next == null) {
                try {
                    stateChanged.await()
                } catch (_: InterruptedException) {
                    Thread.interrupted()
                }
                continue
            }
            if (next.generation != generation) {
                requestQueue.removeFirst()
                continue
            }
            val rate = streamSampleRateHz
            if (rate != null && bufferedBytesLocked() >= effectiveBufferCapBytes(rate)) {
                try {
                    stateChanged.await()
                } catch (_: InterruptedException) {
                    Thread.interrupted()
                }
                continue
            }
            requestQueue.removeFirst()
            inFlightSynth = ActiveSynth(
                generation = next.generation,
                utteranceId = next.utteranceId,
                isSpeak = next is QueuedRequest.Speak,
                startedAtMs = clock.nowMs(),
                synthesisFinished = next is QueuedRequest.Silence,
            )
            stateChanged.signalAll()
            return next
        }
        null
    }

    private fun handleSpeak(req: QueuedRequest.Speak) {
        val audio: SynthesizedAudio = try {
            runBlocking {
                val deferred = async {
                    engine.synthesize(req.text, req.voice, req.speed)
                }
                lock.withLock {
                    activeSynthJob = deferred
                    if (shutDown || generation != req.generation || inFlightSynth?.timedOut == true) {
                        deferred.cancel()
                    }
                }
                try {
                    deferred.await()
                } finally {
                    lock.withLock {
                        if (activeSynthJob === deferred) {
                            activeSynthJob = null
                        }
                    }
                }
            }
        } catch (_: Exception) {
            Thread.interrupted()
            lock.withLock {
                val active = inFlightSynth
                val wasTimedOut = active?.timedOut == true
                inFlightSynth = null
                if (!shutDown && generation == req.generation && !wasTimedOut) {
                    enqueueErrorSegmentLocked(req.generation, req.utteranceId, isSpeak = true)
                }
                stateChanged.signalAll()
            }
            return
        }

        lock.withLock {
            val active = inFlightSynth
            if (shutDown || generation != req.generation || active?.timedOut == true) {
                inFlightSynth = null
                stateChanged.signalAll()
                return
            }
            active?.synthesisFinished = true
            val rate = audio.sampleRateHz
            val rateMismatch = streamSampleRateHz != null && streamSampleRateHz != rate
            if (rate <= 0 || audio.samples.isEmpty() || rateMismatch) {
                inFlightSynth = null
                enqueueErrorSegmentLocked(req.generation, req.utteranceId, isSpeak = true)
                stateChanged.signalAll()
                return
            }
            if (streamSampleRateHz == null) {
                streamSampleRateHz = rate
            }
        }

        pushPcm(req, audio.sampleRateHz, audio.samples.size.toLong(), audio.samples)
    }

    private fun handleSilence(req: QueuedRequest.Silence) {
        val rate = lock.withLock {
            if (shutDown || generation != req.generation) {
                inFlightSynth = null
                stateChanged.signalAll()
                return
            }
            val resolved = streamSampleRateHz ?: resolveFallbackSampleRate().also {
                if (it > 0) streamSampleRateHz = it
            }
            if (resolved <= 0) {
                inFlightSynth = null
                enqueueErrorSegmentLocked(req.generation, req.utteranceId, isSpeak = false)
                stateChanged.signalAll()
                return
            }
            resolved
        }

        pushPcm(req, rate, Pcm16.msToFrames(req.durationMs, rate), null)
    }

    private fun pushPcm(req: QueuedRequest, rate: Int, frames: Long, samples: FloatArray?) {
        val capBytes = effectiveBufferCapBytes(rate)
        val capFrames = capBytes / PCM16_BYTES_PER_FRAME
        val chunkFrames = Pcm16.msToFrames(config.chunkDurationMs, rate)
            .toInt()
            .coerceIn(1, capFrames)
        val effectiveGain = if (!muted && req is QueuedRequest.Speak) req.volume else 0f

        var sampleOffset = 0L
        var segment: UtteranceSegment? = null
        var handoffEpoch = -1L

        while (sampleOffset < frames) {
            val framesToPush = lock.withLock {
                while (!shutDown &&
                    generation == req.generation &&
                    (segment == null || outputEpoch == handoffEpoch) &&
                    bufferedBytesLocked() >= capBytes
                ) {
                    try {
                        stateChanged.await()
                    } catch (_: InterruptedException) {
                        Thread.interrupted()
                    }
                }
                if (shutDown || generation != req.generation || (segment != null && outputEpoch != handoffEpoch)) {
                    inFlightSynth = null
                    stateChanged.signalAll()
                    return
                }
                val freeBytes = Pcm16.alignToFrameBytes(capBytes - bufferedBytesLocked())
                val freeFrames = (freeBytes / PCM16_BYTES_PER_FRAME).coerceAtLeast(1)
                minOf(frames - sampleOffset, chunkFrames.toLong(), freeFrames.toLong()).toInt()
            }

            val encoded = if (samples == null) ByteArray(framesToPush * PCM16_BYTES_PER_FRAME) else Pcm16.encodeMono16Le(
                src = samples,
                srcOffset = sampleOffset.toInt(),
                frameCount = framesToPush,
                gain = effectiveGain,
            )

            lock.withLock {
                if (shutDown || generation != req.generation || (segment != null && outputEpoch != handoffEpoch)) {
                    inFlightSynth = null
                    stateChanged.signalAll()
                    return
                }
                if (segment == null) {
                    handoffEpoch = outputEpoch
                }
                val seg = segment ?: UtteranceSegment(
                    generation = req.generation,
                    utteranceId = req.utteranceId,
                    startFrame = plannedFramesForGen,
                    endFrame = null,
                    isSpeak = req is QueuedRequest.Speak,
                ).also {
                    segment = it
                    segments.addLast(it)
                    inFlightSynth?.handoffStarted = true
                }
                pcmQueue.addLast(PcmChunk(req.generation, handoffEpoch, encoded, 0, encoded.size))
                queuedPcmBytes += encoded.size
                plannedFramesForGen += framesToPush.toLong()
                sampleOffset += framesToPush
                if (sampleOffset >= frames) {
                    seg.endFrame = plannedFramesForGen
                }
                stateChanged.signalAll()
            }
        }

        lock.withLock {
            inFlightSynth = null
            stateChanged.signalAll()
        }
    }

    // -- playback & watchdog loop (owns all PcmAudioSink calls) ---------------

    private fun runPlaybackLoop() {
        var sink: PcmAudioSink? = null
        var sinkGeneration = -1L
        var sinkOutputEpoch = -1L
        var sinkBytesWritten = 0L
        var sinkHeadFrames = 0L
        var sinkPlaying = false
        var lastHeadProgressMs = 0L
        var hadUnplayedFrames = false

        fun closeSink() {
            val current = sink ?: return
            sink = null
            sinkGeneration = -1L
            sinkOutputEpoch = -1L
            sinkBytesWritten = 0L
            sinkHeadFrames = 0L
            sinkPlaying = false
            hadUnplayedFrames = false
            runCatching { current.release() }
            val finalUnderruns = runCatching { current.underrunCount() }.getOrDefault(0)
            metricsLock.withLock {
                retiredUnderruns += finalUnderruns
                if (activeSinkForMetrics === current) {
                    activeSinkForMetrics = null
                }
            }
        }

        while (true) {
            val tickStartMs = clock.nowMs()
            var sinkFailed = false
            var failedGen = -1L
            var failedEpoch = -1L
            var sinkFullThisTick = false

            val snap = lock.withLock {
                PlaybackSnapshot(shutDown, generation, outputEpoch, streamSampleRateHz)
            }
            if (snap.shutDown) {
                closeSink()
                return
            }
            if (sink != null && (sinkGeneration != snap.generation || sinkOutputEpoch != snap.outputEpoch)) {
                closeSink()
            }

            // Open sink lazily on the first ready PCM chunk for this generation/epoch.
            val hasPcmReady = lock.withLock {
                !shutDown &&
                    generation == snap.generation &&
                    outputEpoch == snap.outputEpoch &&
                    pcmQueue.firstOrNull()?.let {
                        it.generation == snap.generation && it.outputEpoch == snap.outputEpoch
                    } == true
            }
            if (sink == null && hasPcmReady && snap.sampleRateHz != null) {
                val capBytes = effectiveBufferCapBytes(snap.sampleRateHz)
                val requestedTrackBytes = minOf(
                    Pcm16.msToBytes(config.trackBufferMs, snap.sampleRateHz)
                        .coerceAtLeast(PCM16_BYTES_PER_FRAME),
                    capBytes,
                )
                val opened = try {
                    sinkFactory.open(snap.sampleRateHz, requestedTrackBytes, muted)
                } catch (_: Exception) {
                    null
                }
                if (opened == null) {
                    sinkFailed = true
                    failedGen = snap.generation
                    failedEpoch = snap.outputEpoch
                } else {
                    sink = opened
                    sinkGeneration = snap.generation
                    sinkOutputEpoch = snap.outputEpoch
                    sinkBytesWritten = 0L
                    sinkHeadFrames = 0L
                    sinkPlaying = false
                    hadUnplayedFrames = false
                    lastHeadProgressMs = clock.nowMs()
                    metricsLock.withLock {
                        activeSinkForMetrics = opened
                    }
                }
            }

            // Drain available PCM chunks into the non-blocking sink.
            if (!sinkFailed && sink != null) {
                val activeSink = sink!!
                while (true) {
                    val chunk = lock.withLock {
                        if (shutDown || generation != sinkGeneration || outputEpoch != sinkOutputEpoch) {
                            null
                        } else {
                            val head = pcmQueue.firstOrNull()
                            if (head != null &&
                                head.generation == sinkGeneration &&
                                head.outputEpoch == sinkOutputEpoch
                            ) {
                                head
                            } else {
                                null
                            }
                        }
                    } ?: break

                    val written = try {
                        activeSink.write(chunk.bytes, chunk.offset, chunk.remaining)
                    } catch (_: Exception) {
                        -1
                    }
                    if (written < 0) {
                        sinkFailed = true
                        failedGen = sinkGeneration
                        failedEpoch = sinkOutputEpoch
                        break
                    }
                    if (written == 0) {
                        sinkFullThisTick = true
                        break
                    }

                    lock.withLock {
                        if (!shutDown && generation == sinkGeneration && outputEpoch == sinkOutputEpoch) {
                            val accepted = written.coerceAtMost(chunk.remaining)
                            chunk.offset += accepted
                            queuedPcmBytes = (queuedPcmBytes - accepted).coerceAtLeast(0)
                            if (chunk.remaining <= 0 && pcmQueue.firstOrNull() === chunk) {
                                pcmQueue.removeFirst()
                            }
                            sinkBytesWritten += accepted.toLong()
                            val writtenFrames = sinkBytesWritten / PCM16_BYTES_PER_FRAME
                            sinkUnplayedBytes =
                                ((writtenFrames - sinkHeadFrames).coerceAtLeast(0L) * PCM16_BYTES_PER_FRAME).toInt()
                        }
                    }
                }

                if (!sinkFailed && !sinkPlaying && sinkBytesWritten >= PCM16_BYTES_PER_FRAME) {
                    val started = try {
                        activeSink.play()
                        true
                    } catch (_: Exception) {
                        false
                    }
                    if (!started) {
                        sinkFailed = true
                        failedGen = sinkGeneration
                        failedEpoch = sinkOutputEpoch
                    } else {
                        sinkPlaying = true
                        lastHeadProgressMs = clock.nowMs()
                    }
                }

            }

            val nowMs = clock.nowMs()
            if (sinkFullThisTick && !sinkPlaying && nowMs - lastHeadProgressMs >= config.playbackStallTimeoutMs) {
                sinkFailed = true
                failedGen = sinkGeneration
                failedEpoch = sinkOutputEpoch
            }
            val eventsToEmit = mutableListOf<CallbackEvent>()

            // Poll playback head, update bufferedBytes, and check for playback head stall.
            if (!sinkFailed && sink != null && sinkPlaying) {
                val activeSink = sink!!
                val writtenFrames = sinkBytesWritten / PCM16_BYTES_PER_FRAME
                val observedHead = try {
                    activeSink.playbackHeadFrames()
                } catch (_: Exception) {
                    sinkFailed = true
                    failedGen = sinkGeneration
                    failedEpoch = sinkOutputEpoch
                    sinkHeadFrames
                }
                if (!sinkFailed) {
                    val clampedHead = observedHead.coerceAtMost(writtenFrames)
                    if (clampedHead > sinkHeadFrames) {
                        sinkHeadFrames = clampedHead
                        lastHeadProgressMs = nowMs
                    }
                    val hasUnplayed = writtenFrames > sinkHeadFrames
                    if (hasUnplayed && !hadUnplayedFrames) {
                        lastHeadProgressMs = nowMs
                    }
                    hadUnplayedFrames = hasUnplayed

                    if (hasUnplayed && (nowMs - lastHeadProgressMs) >= config.playbackStallTimeoutMs) {
                        sinkFailed = true
                        failedGen = sinkGeneration
                        failedEpoch = sinkOutputEpoch
                    } else {
                        lock.withLock {
                            if (!shutDown && generation == sinkGeneration && outputEpoch == sinkOutputEpoch) {
                                val newUnplayed =
                                    ((writtenFrames - sinkHeadFrames).coerceAtLeast(0L) * PCM16_BYTES_PER_FRAME).toInt()
                                if (newUnplayed != sinkUnplayedBytes) {
                                    sinkUnplayedBytes = newUnplayed
                                    stateChanged.signalAll()
                                }
                            }
                        }
                    }
                }
            }

            if (sinkFailed) {
                closeSink()
                lock.withLock {
                    if (!shutDown && generation == failedGen && outputEpoch == failedEpoch) {
                        outputEpoch++
                        pcmQueue.clear()
                        queuedPcmBytes = 0
                        sinkUnplayedBytes = 0
                        plannedFramesForGen = 0L
                        while (segments.isNotEmpty()) {
                            val seg = segments.removeFirst()
                            if (seg.generation == failedGen && !seg.doneEmitted) {
                                eventsToEmit.add(CallbackEvent(failedGen, seg.utteranceId, CallbackKind.Error))
                            }
                        }
                        stateChanged.signalAll()
                    }
                }
            }

            // Synthesis stall watchdog + playback-head boundary callbacks.
            var cancelJob: Job? = null
            var interruptSynth: Thread? = null
            lock.withLock {
                if (!shutDown) {
                    val active = inFlightSynth
                    if (active != null && !active.synthesisFinished) {
                        // A native call can outlive a seek and block the new queue.
                        val stale = active.generation != generation
                        if (!stale && !active.timedOut && nowMs - active.startedAtMs >= config.synthesisTimeoutMs) {
                            active.timedOut = true
                            lastStallEscalationMs = nowMs
                            enqueueErrorSegmentLocked(generation, active.utteranceId, active.isSpeak)
                            cancelJob = activeSynthJob
                            interruptSynth = synthThread
                            stateChanged.signalAll()
                        } else if ((stale || active.timedOut) &&
                            requestQueue.isNotEmpty() &&
                            (nowMs - lastStallEscalationMs) >= config.synthesisTimeoutMs
                        ) {
                            val nextReq = requestQueue.firstOrNull()
                            if (nextReq != null && nextReq.generation == generation) {
                                requestQueue.removeFirst()
                                lastStallEscalationMs = nowMs
                                enqueueErrorSegmentLocked(
                                    generation,
                                    nextReq.utteranceId,
                                    nextReq is QueuedRequest.Speak,
                                )
                                stateChanged.signalAll()
                            }
                        }
                    }

                    val currentHead =
                        if (sink != null && sinkGeneration == generation && sinkOutputEpoch == outputEpoch) {
                            sinkHeadFrames
                        } else {
                            0L
                        }
                    val currentWritten =
                        if (sink != null && sinkGeneration == generation && sinkOutputEpoch == outputEpoch) {
                            (sinkBytesWritten / PCM16_BYTES_PER_FRAME)
                        } else {
                            0L
                        }

                    while (segments.isNotEmpty()) {
                        val seg = segments.first()
                        if (seg.generation != generation) {
                            segments.removeFirst()
                            continue
                        }
                        if (seg.isError) {
                            if (currentHead >= seg.startFrame) {
                                segments.removeFirst()
                                eventsToEmit.add(CallbackEvent(generation, seg.utteranceId, CallbackKind.Error))
                                continue
                            }
                            break
                        }
                        if (!seg.startedEmitted) {
                            if (currentWritten > seg.startFrame && currentHead > seg.startFrame) {
                                seg.startedEmitted = true
                                eventsToEmit.add(CallbackEvent(generation, seg.utteranceId, CallbackKind.Start))
                            } else {
                                break
                            }
                        }
                        val endFrame = seg.endFrame
                        if (endFrame != null && currentHead >= endFrame) {
                            seg.doneEmitted = true
                            segments.removeFirst()
                            eventsToEmit.add(CallbackEvent(generation, seg.utteranceId, CallbackKind.Done))
                        } else {
                            break
                        }
                    }
                }
            }

            cancelJob?.cancel()
            interruptSynth?.interrupt()

            for (event in eventsToEmit) {
                val target = lock.withLock {
                    if (!shutDown && generation == event.generation) listener else null
                } ?: break
                try {
                    when (event.kind) {
                        CallbackKind.Start -> target.onStart(event.utteranceId)
                        CallbackKind.Done -> target.onDone(event.utteranceId)
                        CallbackKind.Error -> target.onError(event.utteranceId)
                    }
                } catch (_: Exception) {
                }
            }

            lock.withLock {
                if (shutDown) return@withLock
                val sinkStale = sink != null && (sinkGeneration != generation || sinkOutputEpoch != outputEpoch)
                val morePcmReady = pcmQueue.isNotEmpty() && (
                    sink == null ||
                        (sinkGeneration == generation && sinkOutputEpoch == outputEpoch && !sinkFullThisTick)
                    )
                if (sinkStale || morePcmReady || eventsToEmit.isNotEmpty()) {
                    return@withLock
                }
                if (clock.nowMs() != tickStartMs) {
                    return@withLock
                }
                val needsPolling =
                    (sink != null && sinkPlaying && (sinkBytesWritten / PCM16_BYTES_PER_FRAME) > sinkHeadFrames) ||
                        (inFlightSynth != null && inFlightSynth?.generation == generation) ||
                        requestQueue.isNotEmpty() ||
                        segments.isNotEmpty()
                try {
                    if (needsPolling) {
                        clock.await(lock, stateChanged, config.pollIntervalMs)
                    } else {
                        stateChanged.await()
                    }
                } catch (_: InterruptedException) {
                    Thread.interrupted()
                }
            }
        }
    }
}
