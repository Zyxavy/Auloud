package app.auloud.player

import android.app.Instrumentation
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.render.AndroidAudioEncoder
import app.auloud.player.render.EncoderConfig
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Test

class P15AacTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test
    fun compareBitrates() {
        val baseline = EncoderConfig()
        check(baseline.bitRateBps == 64_000)
        val candidate = baseline.copy(bitRateBps = 32_000)
        // 32 syllables of 256 ms each, exactly 192 AAC frames at 24 kHz.
        val pcm = List(32) { syllable ->
            val pitch = 110 + (syllable * 17) % 73
            FloatArray(6144) { sample ->
                if (syllable % 8 == 7 || sample >= 4800) return@FloatArray 0f
                val phase = 2 * PI * pitch * sample / 24_000
                val envelope = sin(PI * sample / 4800)
                (envelope * (0.45 * sin(phase) + 0.25 * sin(4 * phase) +
                    0.15 * sin(12 * phase) + 0.08 * sin(22 * phase))).toFloat()
            }
        }
        val rates = listOf(baseline, candidate)
        var maxDurationErrorUs = 0L
        for (pair in 1..5) {
            val order = if (pair % 2 == 1) rates else rates.reversed()
            for ((index, config) in order.withIndex()) {
                val file = File.createTempFile("p15", ".m4a", runner.targetContext.cacheDir)
                try {
                    val start = System.nanoTime()
                    val encoder = AndroidAudioEncoder(1, file.path, config)
                    try {
                        pcm.forEach(encoder::writePcm)
                        encoder.finish(196_608L, 8192)
                    } catch (failure: Throwable) {
                        encoder.abort()
                        throw failure
                    }
                    val elapsedNs = System.nanoTime() - start
                    val bytes = file.length()
                    val durationUs = trackDurationUs(file)
                    runner.sendStatus(0, Bundle().apply {
                        putString(
                            Instrumentation.REPORT_KEY_STREAMRESULT,
                            "\nP15_AAC pair=$pair order=${index + 1} target_bps=${config.bitRateBps} " +
                                "bytes=$bytes input_us=8192000 duration_us=$durationUs encode_ns=$elapsedNs\n"
                        )
                    })
                    check(bytes > 0)
                    maxDurationErrorUs = maxOf(maxDurationErrorUs, abs(durationUs - 8_192_000L))
                } finally {
                    file.delete()
                }
            }
        }
        check(maxDurationErrorUs <= 50_000L) { "Maximum AAC duration error was $maxDurationErrorUs us" }
    }

    private fun trackDurationUs(file: File): Long {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            check(extractor.trackCount == 1)
            val format = extractor.getTrackFormat(0)
            check(format.getString(MediaFormat.KEY_MIME) == EncoderConfig.MIME_TYPE)
            check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 24_000)
            check(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
            return format.getLong(MediaFormat.KEY_DURATION)
        } finally {
            extractor.release()
        }
    }
}
