package app.auloud.player.tts

import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

class SpeechBaselineTest {
    private data class Event(val id: String, val type: String, val time: Long = elapsedRealtime())

    @Test
    fun warmOfflineSpeech() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val trials = args.getString("trials", "5").toInt()
        require(trials > 0)
        val pdf1 = args.getString("pdf1") == "true"
        val pages = args.getString("count", "20").toInt()
        val target = args.getString("target", "early")
        val page = when (target) {
            "early" -> 1
            "late" -> pages * 9 / 10
            else -> error("Unknown PDF1 target: $target")
        }
        val sentence = "Page $page sentence one begins at the harbor."
        val init = elapsedRealtime()
        val driver = AndroidStreamTtsDriver(runner.targetContext)
        val events = LinkedBlockingQueue<Event>()
        try {
            val deadline = elapsedRealtime() + 15_000
            while (!driver.isReady && elapsedRealtime() < deadline) Thread.sleep(50)
            check(driver.isReady) { "System speech engine did not initialize" }
            val voice = args.getString("voice") ?: driver.defaultVoiceName()
                ?: error("Specify an installed offline voice")
            check(voice in driver.offlineVoiceNames()) { "Voice is unavailable offline" }
            driver.setListener(object : StreamTtsListener {
                override fun onStart(utteranceId: String) { events.add(Event(utteranceId, "start")) }
                override fun onDone(utteranceId: String) { events.add(Event(utteranceId, "done")) }
                override fun onError(utteranceId: String, failure: StreamFailure) { events.add(Event(utteranceId, "error")) }
            })

            fun expect(id: String, type: String): Long {
                val event = events.poll(30, TimeUnit.SECONDS) ?: error("Missing $type for $id")
                check(event.id == id && event.type == type) { "Expected $type for $id, got $event" }
                return event.time
            }

            val lines = listOf(
                "The tide was rising.",
                "A small boat crossed the bay.",
                "We walked along the shore.",
                "By noon the sky was clear."
            )
            for (trial in 0..trials) {
                val count = if (trial == 0 || pdf1) 1 else lines.size * 2
                fun queue(index: Int) {
                    val text = if (pdf1) sentence else lines[index % lines.size]
                    check(driver.speak(text, voice, 1f, 0f, "$trial:$index"))
                }
                val starts = JSONArray()
                val ends = JSONArray()
                val begin = elapsedRealtime()
                repeat(minOf(count, StreamPlanner.QUEUE_AHEAD)) { queue(it) }
                repeat(count) { index ->
                    starts.put(expect("$trial:$index", "start") - begin)
                    val next = index + StreamPlanner.QUEUE_AHEAD
                    if (next < count) queue(next)
                    ends.put(expect("$trial:$index", "done") - begin)
                }
                if (trial == 0 && !pdf1) continue
                val row = JSONObject()
                    .put("format", "speech")
                    .put("trial", trial)
                    .put("voice", voice)
                    .put("starts_ms", starts)
                    .put("ends_ms", ends)
                if (pdf1) {
                    row.put("count", pages)
                        .put("target", target)
                        .put("page", page)
                        .put("sentence", sentence)
                        .put("voice_state", if (trial == 0) "new_driver" else "warm")
                        .put("request_to_onStart_ms", starts.getLong(0))
                    if (trial == 0) row.put("init_to_onStart_ms", begin - init + starts.getLong(0))
                }
                runner.sendStatus(0, Bundle().apply {
                    putString("performanceMeasurements", row.toString())
                })
            }
        } finally {
            driver.setListener(null)
            driver.stop()
            driver.shutdown()
        }
    }
}
