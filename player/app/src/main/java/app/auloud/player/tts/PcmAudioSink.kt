package app.auloud.player.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val PCM16_BYTES_PER_FRAME = 2

/**
 * Pure mono 16-bit little-endian PCM helpers shared by live neural streaming
 * (P4) and cached-PCM replay (P6).
 */
internal object Pcm16 {

    private const val MAX_DURATION_MS = 3_600_000L

    /** Floor [bytes] down to a whole 16-bit mono frame boundary. */
    fun alignToFrameBytes(bytes: Int): Int =
        (bytes.coerceAtLeast(0) / PCM16_BYTES_PER_FRAME) * PCM16_BYTES_PER_FRAME

    /** Nearest whole frame count for [durationMs] at [sampleRateHz] (0 if non-positive). */
    fun msToFrames(durationMs: Long, sampleRateHz: Int): Long {
        if (durationMs <= 0L || sampleRateHz <= 0) return 0L
        val clampedMs = durationMs.coerceAtMost(MAX_DURATION_MS)
        return ((clampedMs * sampleRateHz.toLong() + 500L) / 1000L).coerceAtLeast(1L)
    }

    /** Frame-aligned byte count for [durationMs] at [sampleRateHz]. */
    fun msToBytes(durationMs: Long, sampleRateHz: Int): Int {
        val frames = msToFrames(durationMs, sampleRateHz)
        if (frames <= 0L) return 0
        val maxEvenBytes = (Int.MAX_VALUE - 1).toLong()
        return (frames * PCM16_BYTES_PER_FRAME).coerceAtMost(maxEvenBytes).toInt()
    }

    /**
     * Encode [frameCount] mono float samples from [src] starting at [srcOffset]
     * into little-endian signed 16-bit PCM bytes scaled by [gain] (0..1).
     * Non-finite samples map to silence (0).
     */
    fun encodeMono16Le(
        src: FloatArray,
        srcOffset: Int,
        frameCount: Int,
        gain: Float,
        dst: ByteArray = ByteArray(frameCount * PCM16_BYTES_PER_FRAME),
    ): ByteArray {
        require(srcOffset >= 0 && frameCount >= 0 && srcOffset + frameCount <= src.size) {
            "source slice [$srcOffset, ${srcOffset + frameCount}) out of bounds for size ${src.size}"
        }
        val neededBytes = frameCount * PCM16_BYTES_PER_FRAME
        require(dst.size >= neededBytes) {
            "destination buffer too small: ${dst.size} < $neededBytes"
        }
        val safeGain = if (gain.isFinite()) gain.coerceIn(0.0f, 1.0f) else 1.0f
        if (safeGain == 0.0f) {
            dst.fill(0, 0, neededBytes)
            return dst
        }
        var outIdx = 0
        for (i in 0 until frameCount) {
            val sample = src[srcOffset + i]
            val pcm = if (sample.isFinite()) {
                (sample * safeGain * 32767.0f).toInt().coerceIn(-32768, 32767)
            } else {
                0
            }
            dst[outIdx++] = (pcm and 0xFF).toByte()
            dst[outIdx++] = ((pcm ushr 8) and 0xFF).toByte()
        }
        return dst
    }
}

/**
 * Streaming mono 16-bit little-endian PCM output seam.
 *
 * Reusable across live neural streaming (P4) and cached-PCM replay (P6).
 * Pure Kotlin interface so JVM tests inject a deterministic fake; Android runs
 * [AndroidPcmAudioSink] over a streaming `AudioTrack`.
 */
internal interface PcmAudioSink {
    val sampleRateHz: Int
    val bufferSizeBytes: Int

    /**
     * Non-blocking write of PCM-16 LE mono bytes from [data] starting at
     * [offset] for [sizeInBytes]. Returns bytes written (>= 0), or a negative
     * error code on output failure.
     */
    fun write(data: ByteArray, offset: Int, sizeInBytes: Int): Int

    /** Start playback (idempotent). */
    fun play()

    /** Monotonic count of frames consumed by output hardware since open. */
    fun playbackHeadFrames(): Long

    /** Cumulative underruns reported by this sink (safe to read after [release]). */
    fun underrunCount(): Int

    /** Pause, flush buffered audio, and release underlying resources (idempotent). */
    fun release()
}

/** Factory seam for opening a streaming [PcmAudioSink] at a given native rate. */
internal fun interface PcmAudioSinkFactory {
    fun open(sampleRateHz: Int, requestedBufferBytes: Int, muted: Boolean): PcmAudioSink
}

/**
 * Production Android streaming PCM sink backed by `AudioTrack` (`MODE_STREAM`).
 *
 * API 24 safe: `AudioTrack.Builder`, `WRITE_NON_BLOCKING`, `setVolume`,
 * `getBufferSizeInFrames`, and `getUnderrunCount` are all available on API 24+.
 * Reusable by P6 cached-PCM replay.
 */
internal class AndroidPcmAudioSink(
    override val sampleRateHz: Int,
    requestedBufferBytes: Int,
    muted: Boolean = false,
) : PcmAudioSink {

    private val lock = ReentrantLock()
    private val track: AudioTrack
    override val bufferSizeBytes: Int

    private var playing = false
    private var released = false
    private var lastRawUnsignedHead = 0L
    private var totalHeadFrames = 0L
    private var lastUnderrunCount = 0

    init {
        require(sampleRateHz > 0) { "sampleRateHz must be positive: $sampleRateHz" }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            throw IllegalStateException(
                "AudioTrack.getMinBufferSize failed ($minBuffer) for $sampleRateHz Hz"
            )
        }
        val alignedMin =
            ((minBuffer + PCM16_BYTES_PER_FRAME - 1) / PCM16_BYTES_PER_FRAME) * PCM16_BYTES_PER_FRAME
        val alignedRequested = Pcm16.alignToFrameBytes(requestedBufferBytes)
        val targetBuffer = maxOf(alignedMin, alignedRequested)

        val built = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(targetBuffer)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (built.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { built.release() }
            throw IllegalStateException("AudioTrack failed to initialize for $sampleRateHz Hz")
        }

        if (muted) {
            if (built.setVolume(0f) != AudioTrack.SUCCESS) {
                built.release()
                error("Could not mute test playback")
            }
        }

        track = built
        val actualBytes = runCatching { built.bufferSizeInFrames * PCM16_BYTES_PER_FRAME }
            .getOrDefault(targetBuffer)
        bufferSizeBytes = if (actualBytes > 0) actualBytes else targetBuffer
    }

    override fun write(data: ByteArray, offset: Int, sizeInBytes: Int): Int = lock.withLock {
        if (released) return AudioTrack.ERROR_INVALID_OPERATION
        val aligned = Pcm16.alignToFrameBytes(sizeInBytes)
        if (aligned <= 0) return 0
        track.write(data, offset, aligned, AudioTrack.WRITE_NON_BLOCKING)
    }

    override fun play() = lock.withLock {
        if (released || playing) return
        track.play()
        playing = true
    }

    override fun playbackHeadFrames(): Long = lock.withLock {
        if (released) return totalHeadFrames
        val rawUnsigned = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        val delta = (rawUnsigned - lastRawUnsignedHead) and 0xFFFF_FFFFL
        // Ignore implausible backward jumps (> 2^31 unsigned delta) from HAL jitter.
        if (delta < 0x8000_0000L) {
            totalHeadFrames += delta
            lastRawUnsignedHead = rawUnsigned
        }
        totalHeadFrames
    }

    override fun underrunCount(): Int = lock.withLock {
        if (released) return lastUnderrunCount
        val current = runCatching { track.underrunCount }.getOrDefault(lastUnderrunCount)
        if (current > lastUnderrunCount) {
            lastUnderrunCount = current
        }
        lastUnderrunCount
    }

    override fun release() = lock.withLock {
        if (released) return
        runCatching {
            val current = track.underrunCount
            if (current > lastUnderrunCount) {
                lastUnderrunCount = current
            }
        }
        released = true
        playing = false
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
        Unit
    }
}

/** Default production [PcmAudioSinkFactory] opening [AndroidPcmAudioSink]. */
internal object AndroidPcmAudioSinkFactory : PcmAudioSinkFactory {
    override fun open(sampleRateHz: Int, requestedBufferBytes: Int, muted: Boolean): PcmAudioSink =
        AndroidPcmAudioSink(sampleRateHz, requestedBufferBytes, muted)
}
