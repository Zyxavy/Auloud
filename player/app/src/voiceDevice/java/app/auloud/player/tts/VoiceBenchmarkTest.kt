package app.auloud.player.tts

import android.os.Build
import android.os.Debug
import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceBenchmarkTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private var loadMs = 0.0

    private fun thermal() = if (Build.VERSION.SDK_INT >= 29) {
        context.getSystemService(PowerManager::class.java).currentThermalStatus
    } else -1

    private fun elapsed(start: Long) = (System.nanoTime() - start) / 1e6

    private fun passage(trial: Int): List<String> {
        val names = listOf("Anna", "David", "Peter", "Lucy", "Helen", "Robert", "Alice", "James", "Mary", "Daniel")
        val endings = listOf(
            "opened the gate.", "could see a light across the bay.",
            "took the early train.", "found a note beside the door.",
            "watched the tide rise.", "waited until the rain stopped.",
            "turned the page.", "heard a bird in the garden.",
            "went back inside.", "put the flowers in a vase.",
            "walked down the hill.", "called to the boy across the road.",
            "checked the time.", "wrote a letter to a friend.",
            "stopped at the bridge.", "saw a boat on the river.",
            "left the room.", "set a cup on the table.",
            "rang the bell.", "heard the wind in the trees.",
            "lit a candle.", "took the last bus home.",
            "closed the window.", "smiled as the sun came out."
        )
        require(trial in 1..5)
        return List(2 * endings.size) { i ->
            val line = i % endings.size
            val name = names[(line + 2 * (trial - 1) + i / endings.size) % names.size]
            "$name ${endings[line]}"
        }
    }

    @Test
    fun measure() = runBlocking {
        check(context.packageName == "app.auloud.player.voicesbench")
        val pack = args.getString("pack")!!
        val threads = args.getString("threads")!!.toInt()
        val trial = args.getString("trial")!!.toInt()
        val repeats = args.getString("repeats")!!.toInt()
        require(trial > 0 && repeats > 0)
        val lines = if (args.getString("passage") == "varied") passage(trial) else null
        if (lines != null) require(lines.size == repeats * 4)
        val result = File(context.filesDir, "trial.json")
        result.delete()
        val start = Debug.getPss()
        val row = JSONObject().put("pack", pack).put("threads", threads).put("trial", trial)
            .put("pss_start_kb", start).put("thermal_start", thermal())
        if (lines != null) row.put("lines", JSONArray(lines))
        var peak = start
        val sampler = launch(Dispatchers.IO) {
            while (true) {
                peak = maxOf(peak, Debug.getPss())
                delay(100)
            }
        }
        val calls = JSONArray()
        var sample: SynthesizedAudio? = null
        try {
            val packs = ModelPacks.scan(listOf(File(context.filesDir, "voices/$pack")))
            val cold = System.nanoTime()
            val driver = if (pack == "system") AndroidSystemTtsDriver(context) else null
            val engine = when {
                driver != null -> SystemTtsAdapter(driver, context.cacheDir)
                pack == "piper" -> SherpaPiperEngine(packs) { dir, file ->
                    val before = System.nanoTime()
                    SherpaPiperHandle(dir, file).also { loadMs = elapsed(before) }
                }
                else -> SherpaKittenEngine(packs, threads) { model, count ->
                    val before = System.nanoTime()
                    SherpaKittenHandle(model, count).also { loadMs = elapsed(before) }
                }
            }
            try {
                if (driver != null) {
                    require(threads == 0)
                    withTimeout(15_000) { while (!driver.isReady) delay(10) }
                    loadMs = elapsed(cold)
                } else if (pack == "piper") {
                    require(threads == 2)
                } else {
                    require(threads in 1..4)
                }
                val voices = engine.voices()
                val a = if (driver == null) voices.first() else {
                    voices.first { it.id == "system:${driver.defaultVoiceName()}" }
                }
                val b = if (engine is SherpaKittenEngine) voices[1] else a
                suspend fun speak(voice: TtsVoice, text: String, before: Long = System.nanoTime()) {
                    val audio = engine.synthesize(text, voice, 1f)
                    val ms = elapsed(before)
                    check(audio.sampleRateHz > 0 && audio.samples.all { it.isFinite() })
                    check(audio.samples.any { kotlin.math.abs(it) > 0.001f })
                    if (sample == null && trial == 1) sample = audio
                    calls.put(JSONObject().put("voice", voice.id).put("ms", ms)
                        .put("samples", audio.samples.size).put("hz", audio.sampleRateHz))
                }
                speak(a, "The train crossed the river at midnight.", cold)
                repeat(repeats) { block ->
                    for ((index, voice) in listOf(b, a).withIndex()) {
                        val line = if (index == 0) "I heard the whistle." else "The lights went out."
                        val offset = block * 4 + index * 2
                        speak(voice, lines?.get(offset) ?: line)
                        speak(voice, lines?.get(offset + 1) ?: line)
                    }
                }
            } finally {
                when (engine) {
                    is SherpaKittenEngine -> engine.release()
                    is SherpaPiperEngine -> engine.release()
                    else -> driver!!.shutdown()
                }
                if (driver == null) check(engine.voices().isEmpty())
            }
        } finally {
            sampler.cancelAndJoin()
        }
        val after = Debug.getPss()
        row.put("calls", calls).put("load_ms", loadMs).put("thermal_end", thermal())
            .put("pss_peak_kb", maxOf(peak, after)).put("pss_after_kb", after)
        sample?.let { audio ->
            val pcm = ByteBuffer.allocate(audio.samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            audio.samples.forEach { pcm.putShort((it.coerceIn(-1f, 1f) * 32767).toInt().toShort()) }
            File(context.filesDir, "sample.pcm").writeBytes(pcm.array())
        }
        result.writeText(row.toString())
    }
}
