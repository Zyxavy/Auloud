package app.auloud.player.tts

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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NeuralPlaybackTest {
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

    @Test(timeout = 120_000)
    fun measure() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.auloud.player.streambench")
        val args = InstrumentationRegistry.getArguments()
        val pack = args.getString("pack")
        val piper = pack == "piper" || pack == "piper-joe"
        require(piper || pack == "nano-fp32" || pack == "system")
        val trial = args.getString("trial")!!.toInt()
        require(trial in 1..5)
        val day = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday")[trial - 1]
        val lines = sentences.map { "On $day, ${it.replaceFirstChar(Char::lowercase)}" }
        val output = File(context.filesDir, "trial.json")
        check(!output.exists() || output.delete())
        val events = LinkedBlockingQueue<Pair<String, Long>>()
        val listener = object : StreamTtsListener {
            override fun onStart(utteranceId: String) = events.put("start $utteranceId" to System.nanoTime())
            override fun onDone(utteranceId: String) = events.put("done $utteranceId" to System.nanoTime())
            override fun onError(utteranceId: String, failure: StreamFailure) = events.put("error $utteranceId" to System.nanoTime())
        }
        val startPss = Debug.getPss()
        var peakPss = startPss
        var peakBuffer = 0
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Auloud:playback-test")
        val cold = System.nanoTime()
        fun expect(event: String): Double {
            val (actual, time) = events.poll(20, TimeUnit.SECONDS) ?: error("Timeout waiting for $event")
            check(actual == event) { "Expected $event, received $actual" }
            return (time - cold) / 1e6
        }
        val narrator: String
        val dialogue: String
        val driver: StreamTtsDriver
        if (pack == "system") {
            driver = AndroidStreamTtsDriver(context)
            try {
                withTimeout(15_000) { while (!driver.isReady) delay(10) }
                narrator = checkNotNull(driver.defaultVoiceName())
                dialogue = narrator
            } catch (failure: Exception) {
                driver.shutdown()
                throw failure
            }
        } else {
            narrator = when (pack) {
                "piper-joe" -> JOE_MEDIUM.voiceId
                "piper" -> PIPER_LESSAC_VOICE_ID
                else -> "kitten:0"
            }
            dialogue = if (piper) PIPER_LESSAC_VOICE_ID else "kitten:1"
            val packs = ModelPacks.scan(listOf(File(context.filesDir, "voices/$pack")))
            driver = checkNotNull(neuralStreamDriver(packs, narrator, dialogue, muted = true))
        }
        fun queue(index: Int, id: String = index.toString(), speed: Float = 1f) {
            val voice = if (index % 2 == 0) narrator else dialogue
            check(driver.speak(lines[index], voice, speed, 0f, id)) { "Rejected $id" }
        }
        val sampler = launch(Dispatchers.IO) {
            while (true) {
                if (driver is NeuralStreamDriver) peakBuffer = maxOf(peakBuffer, driver.bufferedBytes)
                peakPss = maxOf(peakPss, Debug.getPss())
                delay(100)
            }
        }
        val starts = mutableListOf<Double>()
        val ends = mutableListOf<Double>()
        val result = JSONObject()
        try {
            lock.acquire(120_000)
            result.put("interactive_start", power.isInteractive)
            driver.setListener(listener)
            repeat(4) { queue(it) }
            for (i in lines.indices) {
                starts += expect("start $i")
                ends += expect("done $i")
                check(ends[i] > starts[i])
                if (i + 4 < lines.size) queue(i + 4)
            }
            result.put("interactive_end", power.isInteractive)
            if (driver is NeuralStreamDriver) result.put("underruns", driver.underrunCount)
            sampler.cancelAndJoin()
            if (driver is NeuralStreamDriver) {
                val rate = if (piper) 22_050 else KITTEN_NATIVE_HZ
                check(peakBuffer in 1..minOf(256 * 1024, 4 * rate * 2))
                check(driver.playSilence(300, "pause"))
                queue(4, "cancel")
                queue(5, "stale")
                val pauseStart = expect("start pause")
                val silence = expect("done pause") - pauseStart
                check(silence >= 250) { "300 ms pause lasted $silence ms" }
                expect("start cancel")
                val stopping = System.nanoTime()
                check(driver.stop())
                val stopped = System.nanoTime()
                queue(1, "seek", 1.5f)
                val restart = expect("start seek")
                val duration = expect("done seek") - restart
                check(duration > 0 && duration < ends[1] - starts[1]) { "Speed change failed, got $duration ms" }
                result.put("silence_ms", silence).put("stop_ms", (stopped - stopping) / 1e6)
                    .put("restart_ms", restart - (stopped - cold) / 1e6)
                    .put("speed", 1.5).put("speed_ms", duration)
            }
        } finally {
            sampler.cancel()
            if (lock.isHeld) lock.release()
            driver.shutdown()
        }
        if (driver is NeuralStreamDriver) check(!driver.isReady)
        check(events.isEmpty()) { "Unexpected callbacks $events" }
        result.put("pack", pack).put("trial", trial).put("voice", narrator).put("dialogue", dialogue)
            .put("lines", JSONArray(lines)).put("first_ms", starts.first())
            .put("starts_ms", JSONArray(starts)).put("ends_ms", JSONArray(ends))
            .put("gaps_ms", JSONArray(starts.drop(1).zip(ends) { start, end -> start - end }))
            .put("pss_start_kb", startPss).put("pss_peak_kb", peakPss)
            .put("pss_after_kb", Debug.getPss()).put("peak_buffer_bytes", peakBuffer)
        output.writeText(result.toString())
    }
}
