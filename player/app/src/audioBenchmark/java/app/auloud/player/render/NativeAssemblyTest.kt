package app.auloud.player.render

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.BuildConfig
import java.io.File
import java.io.IOException
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeAssemblyTest {
    private val chapter = BeepSelfCheck.buildChapter(100)
    private val pcm = listOf(16_000, 24_000).associateWith { rate ->
        SpoolPcm.encodeFloatToPcm16(FloatArray(rate) { sin(it * 0.05).toFloat() })
    }
    private val index = SpoolChapterIndex(
        1,
        RenderFingerprint("system", emptyMap(), emptyMap(), emptyMap()),
        chapter.blocks.map { block ->
            val sentence = block.sentences.single()
            val rate = if (sentence.sid % 2 == 0) 24_000 else 16_000
            SpoolSentenceEntry(sentence.sid, sentence.speaker, "tone.pcm", rate, rate, null, 1f)
        },
        emptyMap()
    )
    private val gains = mapOf("narrator" to 1.5, "dialogue" to 1.25)

    private fun requireLibrary() {
        assumeTrue(BuildConfig.NATIVE_AUDIO)
        assertTrue(NativeSentence.available)
    }

    private fun assemble(
        native: Boolean,
        sink: ChapterEncoderSink,
        load: (SpoolSentenceEntry) -> ByteArray = { pcm.getValue(it.sampleRateHz).copyOf() }
    ) = ChapterAssembler.assembleFromSpool(1, chapter, index, load, gains, 0.8, sink, native)

    @Test
    fun interruptedSecondPassAndCorruptSpoolCanRetry() {
        requireLibrary()
        val sink = CollectingEncoderSink()
        assertThrows(IOException::class.java) {
            assemble(true, sink) {
                if (sink.totalSamples > 0) throw IOException("interrupted")
                pcm.getValue(it.sampleRateHz)
            }
        }
        assertFalse(sink.finished)
        assertThrows(IllegalArgumentException::class.java) {
            assemble(true, CollectingEncoderSink()) { ByteArray(1) }
        }
        assertEquals(assemble(false, CollectingEncoderSink()), assemble(true, CollectingEncoderSink()))
    }

    @Test
    fun compareSpoolProcessing() {
        requireLibrary()
        val load: (SpoolSentenceEntry) -> ByteArray = { pcm.getValue(it.sampleRateHz).copyOf() }
        val reference = assemble(false, CollectingEncoderSink())
        assertEquals(3_600_000L, reference.sampleCount)
        assertEquals(150_000, reference.durationMs)
        assertEquals(100, reference.timings.size)
        val rows = StringBuilder("pair,native,cpu_ns,elapsed_ns,art_bytes,hwm_kib\n")
        repeat(10) { pair ->
            for (native in listOf(pair % 2 != 0, pair % 2 == 0)) {
                val sink = CollectingEncoderSink()
                val before = allocated()
                val start = SystemClock.elapsedRealtimeNanos()
                val cpuStart = Debug.threadCpuTimeNanos()
                val result = if (native) {
                    assemble(true, sink, load)
                } else {
                    PhaseOneAssembler.assembleFromSpool(
                        1, chapter, index, { SpoolPcm.decodePcm16(load(it)) }, gains, 0.8, sink
                    )
                }
                val cpu = Debug.threadCpuTimeNanos() - cpuStart
                val elapsed = SystemClock.elapsedRealtimeNanos() - start
                val bytes = allocated() - before
                assertEquals(reference, result)
                assertTrue(sink.finished)
                assertEquals(reference.sampleCount, sink.totalSamples)
                assertEquals(0.8, sink.peak, 0.00001)
                if (pair >= 4) {
                    val hwm = File("/proc/self/status").useLines { lines ->
                        lines.first { it.startsWith("VmHWM:") }.substringAfter(':').trim().substringBefore(' ')
                    }
                    rows.append("${pair - 4},$native,$cpu,$elapsed,$bytes,$hwm\n")
                }
            }
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2, Bundle().apply { putString("audioMeasurements", rows.toString()) }
        )
    }

    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
}
