package app.auloud.player.tts

import android.app.Instrumentation
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.BuildConfig
import app.auloud.player.render.SpoolPcm
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

/** P6 real Piper replay and packed-cache evidence. Synthesis stays muted. */
class SpeechReplayTest {
    private val sentences = listOf(
        "The ferry left at dawn.",
        "We saw a light across the bay.",
        "A bell rang twice.",
        "The captain opened the door.",
        "Rain fell on the deck.",
        "We waited by the window.",
        "The clouds drifted away.",
        "Sunlight filled the cabin."
    )

    private class CountingEngine(private val delegate: TtsEngine) : TtsEngine by delegate {
        var syntheses = 0
            private set

        override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float): SynthesizedAudio {
            syntheses++
            return delegate.synthesize(text, voice, speed)
        }
    }

    @Test(timeout = 300_000)
    fun realPiperReplayAndPackedStorage() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.auloud.player.speechbench")
        val packRoot = File(context.filesDir, "voices/piper")
        val packs = ModelPacks.scan(listOf(packRoot))
        val verified = checkNotNull(verifySelectedPiperPack(packs))
        val delegate = SherpaPiperEngine(packs)
        val counted = CountingEngine(delegate)
        val voice = delegate.voices().singleOrNull { it.id == "piper:en_US-lessac-medium" }
            ?: error("P3 Piper voice en_US-lessac-medium is unavailable in ${packRoot.absolutePath}")
        val modelIdentity = "sherpa-${BuildConfig.SPEECH_ENGINE_VERSION}:piper:en_US-lessac-medium"
        val root = File(context.cacheDir, "speech-replay-${System.nanoTime()}")
        check(root.mkdirs())
        val pairs = JSONArray()
        val storageCorpus = linkedMapOf<String, SynthesizedAudio>()
        try {
            // Warm the loaded native voice before collecting paired replay timings.
            repeat(2) { counted.synthesize("The morning is clear.", voice, 1f) }
            for (pair in 0 until 5) {
                val order = if (pair % 2 == 0) listOf("direct", "cached") else listOf("cached", "direct")
                val row = JSONObject().put("pair", pair + 1).put("order", JSONArray(order))
                for (side in order) {
                    if (side == "direct") {
                        val first = counted.synthesize(sentences.first(), voice, 1f)
                        storageCorpus.putIfAbsent(sentences.first(), first)
                        for (line in sentences.drop(1)) {
                            val audio = counted.synthesize(line, voice, 1f)
                            storageCorpus.putIfAbsent(line, audio)
                        }
                        val before = counted.syntheses
                        val start = System.nanoTime()
                        val replay = counted.synthesize(sentences.first(), voice, 1f)
                        val elapsed = (System.nanoTime() - start) / 1e6
                        check(counted.syntheses - before == 1) { "Direct replay did not run exactly one Piper inference" }
                        check(replay.sampleRateHz == first.sampleRateHz && replay.samples.any { it != 0f })
                        row.put("direct_replay_ms", elapsed)
                            .put("direct_inference_calls", counted.syntheses - before)
                    } else {
                        val db = File(root, "pair-${pair + 1}.sqlite")
                        val cache = SqliteSpeechCache(db)
                        val book = "p6-book-${pair + 1}"
                        val live = BookSpeech(book, SpeechSessions(cache)).piper(counted, verified)
                        val first = live.synthesize(sentences.first(), voice, 1f)
                        storageCorpus.putIfAbsent(sentences.first(), first)
                        for (line in sentences.drop(1)) {
                            storageCorpus.putIfAbsent(line, live.synthesize(line, voice, 1f))
                        }
                        val before = counted.syntheses
                        val start = System.nanoTime()
                        val replay = live.synthesize(sentences.first(), voice, 1f)
                        val elapsed = (System.nanoTime() - start) / 1e6
                        check(replay == first && counted.syntheses == before)
                        row.put("cached_replay_ms", elapsed)
                            .put("cached_replay_inference_calls", counted.syntheses - before)
                            .put("cached_pcm_samples", replay.samples.size)
                            .put("cached_sample_rate_hz", replay.sampleRateHz)
                        cache.close()

                        val reopened = SqliteSpeechCache(db)
                        try {
                            val render = BookSpeech(book, SpeechSessions(reopened)).forRender(counted, packs)
                            check(render.synthesize(sentences.first(), voice, 1f) == first)
                            check(counted.syntheses == before) { "Rendering repeated inference after reopen" }
                        } finally {
                            reopened.close()
                        }
                    }
                }
                pairs.put(row)
            }

            // Compare physical loose PCM files with SQLite for five alternating storage pairs.
            fun treeStats(dir: File): JSONObject {
                val files = dir.walkTopDown().filter { it.isFile }.toList()
                return JSONObject().put("file_count", files.size)
                    .put("bytes", files.sumOf { it.length() })
            }
            val storagePairs = JSONArray()
            for (pair in 0 until 5) {
                val order = if (pair % 2 == 0) listOf("loose_pcm", "sqlite") else listOf("sqlite", "loose_pcm")
                val storageRow = JSONObject().put("pair", pair + 1).put("order", JSONArray(order))
                for (side in order) {
                    val dir = File(root, "storage-${pair + 1}-$side").apply { check(mkdirs()) }
                    if (side == "loose_pcm") {
                        val start = System.nanoTime()
                        val encoded = storageCorpus.values.map { SpoolPcm.encodeFloatToPcm16(it.samples) }
                        val peaks = storageCorpus.values.map { SpoolPcm.peakOf(it.samples) }
                        val encodedAt = System.nanoTime()
                        val decoded = encoded.map(SpoolPcm::decodePcm16)
                        val decodedAt = System.nanoTime()
                        check(peaks.all { it.isFinite() && it > 0 })
                        check(decoded.map { it.size } == storageCorpus.values.map { it.samples.size })
                        storageRow.put("encode_and_peak_ms", (encodedAt - start) / 1e6)
                            .put("decode_ms", (decodedAt - encodedAt) / 1e6)
                        val writeBefore = procIo()
                        for ((index, bytes) in encoded.withIndex()) {
                            File(dir, "sentence-$index.pcm").writeBytes(bytes)
                        }
                        val writeAfter = procIo()
                        val readBefore = procIo()
                        val loaded = dir.listFiles().orEmpty().sortedBy { it.name }.map { it.readBytes() }
                        val readAfter = procIo()
                        check(loaded.size == encoded.size && loaded.indices.all { loaded[it].contentEquals(encoded[it]) })
                        storageRow.put("loose_pcm_files", treeStats(dir))
                            .put("loose_pcm_write_io", ioMetrics(writeBefore, writeAfter))
                            .put("loose_pcm_read_io", ioMetrics(readBefore, readAfter))
                    } else {
                        val db = File(dir, "speech.sqlite")
                        val writeBefore = procIo()
                        SqliteSpeechCache(db).use { cache ->
                            for ((index, entry) in storageCorpus.entries.withIndex()) {
                                cache.put("p6-storage", "model:$modelIdentity:sentence:$index", entry.value)
                            }
                        }
                        val writeAfter = procIo()
                        val readBefore = procIo()
                        val cache = SqliteSpeechCache(db)
                        val loaded = try {
                            val readStart = procIo()
                            val results = (0 until storageCorpus.size).map { index ->
                                cache.get("p6-storage", "model:$modelIdentity:sentence:$index")
                                    ?: error("Packed cache missed corpus entry $index")
                            }
                            storageRow.put("sqlite_lookup_io", ioMetrics(readStart, procIo()))
                            results
                        } finally {
                            cache.close()
                        }
                        val readAfter = procIo()
                        check(loaded.zip(storageCorpus.values).all { (actual, expected) -> actual == expected })
                        storageRow.put("sqlite_files", treeStats(dir))
                            .put("sqlite_write_io", ioMetrics(writeBefore, writeAfter))
                            .put("sqlite_read_io", ioMetrics(readBefore, readAfter))
                    }
                }
                storagePairs.put(storageRow)
            }
            val row = JSONObject()
                .put("format", "speech_replay_p6")
                .put("status", "pass")
                .put("voice", voice.id)
                .put("model_identity", modelIdentity)
                .put("pairs", pairs)
                .put("inference_count_total", counted.syntheses)
                .put("storage_corpus_entries", storageCorpus.size)
                .put("storage_pairs", storagePairs)
                .put("proc_io_note", "syscr/syscw and read_bytes/write_bytes are process counters when /proc/self/io is available; they do not isolate storage-device latency and cache warmth is OS-controlled")
            instrumentation.sendStatus(0, Bundle().apply {
                putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nP6_RESULT ${row}\n")
            })
        } finally {
            delegate.release()
            root.deleteRecursively()
        }
    }

    private fun procIo(): Map<String, Long>? = try {
        File("/proc/self/io").readLines().mapNotNull { line ->
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2) parts[1].toLongOrNull()?.let { parts[0].trimEnd(':') to it } else null
        }.toMap()
    } catch (_: Exception) {
        null
    }

    private fun ioMetrics(before: Map<String, Long>?, after: Map<String, Long>?): JSONObject =
        JSONObject().apply {
            for (key in listOf("syscr", "syscw", "read_bytes", "write_bytes")) {
                put(key, if (before != null && after != null && before[key] != null && after[key] != null) {
                    after.getValue(key) - before.getValue(key)
                } else JSONObject.NULL)
            }
        }
}
