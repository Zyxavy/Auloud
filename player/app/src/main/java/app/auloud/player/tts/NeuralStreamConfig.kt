package app.auloud.player.tts

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock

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
