package app.auloud.player.render

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import app.auloud.player.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.sin
import org.json.JSONObject

internal fun measurePairedAssembly(dir: File, loops: Int, sample: () -> JSONObject) {
    check(BuildConfig.NATIVE_AUDIO && NativeSentence.available && !Process.is64Bit())
    require(loops in 1..500)
    val chapter = BeepSelfCheck.buildChapter(100)
    val rates = listOf(16_000, 22_050, 24_000)
    for (rate in rates) {
        val tone = FloatArray(rate) { sin(it * 0.05).toFloat() }
        File(dir, "$rate.pcm").writeBytes(SpoolPcm.encodeFloatToPcm16(tone))
    }
    val index = SpoolChapterIndex(
        1,
        RenderFingerprint("system", emptyMap(), emptyMap(), emptyMap()),
        chapter.blocks.map { block ->
            val sentence = block.sentences.single()
            val rate = rates[sentence.sid % rates.size]
            SpoolSentenceEntry(sentence.sid, sentence.speaker, "$rate.pcm", rate, rate, null, 1f)
        },
        emptyMap()
    )
    val gains = mapOf("narrator" to 1.5, "dialogue" to 1.25)
    fun assemble(native: Boolean, sink: ChapterEncoderSink): AssembledChapterResult {
        var reads = 0
        val result = ChapterAssembler.assembleFromSpool(1, chapter, index, {
            reads++
            File(dir, it.file).readBytes()
        }, gains, 0.8, sink, native)
        check(reads == 200 && result.timings.size == 100 && result.capGain < 1.0)
        return result
    }

    // Compare every output sample once outside the timed section.
    fun parity(native: Boolean): Pair<AssembledChapterResult, List<Byte>> {
        val hash = MessageDigest.getInstance("SHA-256")
        val sink = CollectingEncoderSink()
        val result = assemble(native, object : ChapterEncoderSink by sink {
            override fun writePcm(chunk: FloatArray) {
                val bytes = ByteBuffer.allocate(chunk.size * 4)
                bytes.asFloatBuffer().put(chunk)
                hash.update(bytes.array())
                sink.writePcm(chunk)
            }
        })
        check(sink.finished && sink.totalSamples == result.sampleCount && sink.peak > 0)
        return result to hash.digest().toList()
    }
    val reference = parity(false)
    check(reference == parity(true)) { "32-bit PCM or timing mismatch" }
    val output = File(dir, "assembly.jsonl")
    FileOutputStream(output).use { stream ->
        for (pair in 1..5) {
            for (native in listOf(pair % 2 == 0, pair % 2 != 0)) {
                val before = sample()
                val start = SystemClock.elapsedRealtime()
                val cpu = Process.getElapsedCpuTime()
                val thread = Debug.threadCpuTimeNanos()
                repeat(loops) {
                    val sink = CollectingEncoderSink()
                    check(assemble(native, sink) == reference.first)
                    check(sink.finished && sink.totalSamples == reference.first.sampleCount)
                }
                val threadNs = Debug.threadCpuTimeNanos() - thread
                val cpuMs = Process.getElapsedCpuTime() - cpu
                val elapsed = SystemClock.elapsedRealtime() - start
                val row = JSONObject().put("pair", pair).put("native", native).put("loops", loops)
                    .put("samples", loops * reference.first.sampleCount)
                    .put("duration_ms", loops.toLong() * reference.first.durationMs)
                    .put("thread_ns", threadNs).put("elapsed_ms", elapsed).put("cpu_ms", cpuMs)
                    .put("before", before).put("after", sample())
                stream.write((row.toString() + "\n").toByteArray())
                stream.fd.sync()
            }
        }
    }
}
