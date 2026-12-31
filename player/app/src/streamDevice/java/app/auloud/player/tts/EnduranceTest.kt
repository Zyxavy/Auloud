package app.auloud.player.tts

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.StreamChapterInput
import app.auloud.player.playback.StreamNavigator
import app.auloud.player.playback.StreamPlayer
import app.auloud.player.playback.StreamPlayerCallbacks
import app.auloud.player.render.measurePairedAssembly
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Test

@UnstableApi
class EnduranceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val power = context.getSystemService(PowerManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val args = InstrumentationRegistry.getArguments()
    private val dir = File(context.filesDir, "p8")

    private fun status() = checkNotNull(context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
    private fun plugged() = status().getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)

    private fun sample(offline: Boolean): JSONObject {
        val info = status()
        val source = info.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        check(source >= 0 && (source == 0) == offline && !power.isInteractive) { "Power or screen state changed" }
        return JSONObject().put("arm64", Process.is64Bit()).put("plugged", source)
            .put("level", info.getIntExtra(BatteryManager.EXTRA_LEVEL, -1))
            .put("temp_deci_c", info.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1))
            .put("charge_uah", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
            .put("thermal", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1)
            .put("pss_kb", Debug.getPss()).put("interactive", power.isInteractive)
    }

    @Test
    fun listen() {
        check(context.packageName == "app.auloud.player.streambench")
        val seconds = args.getString("seconds", "3600").toLong()
        require(seconds in 15..3600)
        val offline = args.getString("unplug") == "true"
        dir.mkdirs()
        require(!Process.is64Bit()) { "Use -PauloudTabE for the 32-bit trial" }
        val state = File(dir, "status")
        val transition = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Auloud:P8-setup")
        transition.setReferenceCounted(false)
        transition.acquire(610_000)
        try {
            if (offline) {
                state.writeText("waiting")
                val until = SystemClock.elapsedRealtime() + 600_000
                var stableSince = SystemClock.elapsedRealtime()
                while (SystemClock.elapsedRealtime() - stableSince < 5000) {
                    check(SystemClock.elapsedRealtime() < until) { "Timed out waiting for unplug" }
                    Thread.sleep(500)
                    if (plugged() != 0 || power.isInteractive) stableSince = SystemClock.elapsedRealtime()
                }
            }
            val loops = args.getString("loops", "0").toInt()
            if (loops > 0) {
                state.writeText("assembly")
                transition.acquire(45 * 60_000L)
                measurePairedAssembly(dir, loops) {
                    check(transition.isHeld)
                    sample(offline)
                }
            }
            for (pack in args.getString("packs", "system,piper").split(",")) {
                require(pack in listOf("system", "piper", "nano-fp32"))
                state.writeText(pack)
                measure(pack, seconds * 1000, offline, transition)
            }
            state.writeText("passed")
        } catch (error: Throwable) {
            state.writeText(error.stackTraceToString())
            throw error
        } finally {
            if (transition.isHeld) transition.release()
        }
    }

    private data class Event(val kind: String, val id: String, val time: Long = SystemClock.elapsedRealtime())

    private fun measure(pack: String, duration: Long, offline: Boolean, transition: PowerManager.WakeLock) {
        transition.acquire(60_000)
        val output = File(dir, "$pack.jsonl")
        output.writeText("")
        val events = LinkedBlockingQueue<Event>()
        val raw = if (pack == "system") AndroidStreamTtsDriver(context) else {
            val name = if (pack == "piper") "piper:en_US-lessac-medium" else "kitten:0"
            val packs = ModelPacks.scan(listOf(File(context.filesDir, "voices/$pack")))
            checkNotNull(neuralStreamDriver(packs, name, name, muted = true))
        }
        val driver = object : StreamTtsDriver by raw {
            override fun setListener(listener: StreamTtsListener?) {
                raw.setListener(listener?.let {
                    object : StreamTtsListener by it {
                        override fun onStart(utteranceId: String) {
                            events.add(Event("start", utteranceId))
                            it.onStart(utteranceId)
                        }
                        override fun onDone(utteranceId: String) {
                            events.add(Event("done", utteranceId))
                            it.onDone(utteranceId)
                        }
                        override fun onError(utteranceId: String, failure: StreamFailure) {
                            events.add(Event("error", utteranceId))
                            it.onError(utteranceId, failure)
                        }
                    }
                })
            }
        }
        val callbacks = object : StreamPlayerCallbacks {
            override fun onChapterDone() = events.put(Event("end", ""))
            override fun onStreamFailed(failure: StreamFailure) = events.put(Event("failed", ""))
            override fun onSidChanged(sid: Int) = Unit
        }
        val navigator = object : StreamNavigator {
            override fun onNextChapter() = error("Unexpected navigation")
            override fun onPreviousChapter() = error("Unexpected navigation")
        }
        var owner: StreamPlayer? = null
        try {
            val timeout = SystemClock.elapsedRealtime() + 15_000
            while (!raw.isReady) {
                check(SystemClock.elapsedRealtime() < timeout)
                Thread.sleep(50)
            }
            val voice = when (pack) {
                "system" -> checkNotNull(raw.defaultVoiceName())
                "piper" -> "piper:en_US-lessac-medium"
                else -> "kitten:0"
            }
            val role = TtsRole.Narrator
            val chapter = StreamChapterInput(
                sentences = (1..2400).map { sid ->
                    StreamSentence(sid, "On trip $sid the ferry left the harbor before the first light of dawn.", role)
                },
                startSid = 1, voiceNames = mapOf(role to voice), speeds = emptyMap(),
                volumes = mapOf(role to 0f), pausesAfterSid = emptyMap(), title = "Ferry", bookTitle = "Trip"
            )
            var start = 0L
            lateinit var player: StreamPlayer
            instrumentation.runOnMainSync {
                player = StreamPlayer(context, driver, navigator, callbacks)
                owner = player
                player.observeFocus = { events.add(Event("focus", it.toString())) }
                check(player.load(chapter))
                player.volume = 0f
                check(player.volume == 0f)
                start = SystemClock.elapsedRealtime()
                player.play()
                check(player.holdsWakeLock)
            }
            transition.release()
            var nextSample = start
            var lastProgress = start
            var active: String? = null
            var completed = 0
            output.bufferedWriter().use { log ->
                while (true) {
                    val now = SystemClock.elapsedRealtime()
                    check(now - lastProgress < 30_000) { "Playback stalled after $completed" }
                    if (now >= nextSample || now - start >= duration) {
                        val row = sample(offline).put("time_ms", now - start).put("voice", voice)
                            .put("cpu_ms", Process.getElapsedCpuTime()).put("held", player.holdsWakeLock)
                            .put("completed", completed).put("underruns", (raw as? NeuralStreamDriver)?.underrunCount ?: -1)
                        log.appendLine(row.toString())
                        log.flush()
                        check(player.holdsWakeLock)
                        if (now - start >= duration) break
                        nextSample = now + 30_000
                    }
                    val event = events.poll(500, TimeUnit.MILLISECONDS) ?: continue
                    log.appendLine(JSONObject().put("time_ms", event.time - start)
                        .put("event", event.kind).put("id", event.id).toString())
                    when (event.kind) {
                        "start" -> {
                            check(active == null && event.id == "s1:${completed + 1}") { "Unexpected $event after $completed" }
                            active = event.id
                            lastProgress = event.time
                        }
                        "done" -> {
                            check(active == event.id)
                            active = null
                            completed++
                            lastProgress = event.time
                        }
                        "focus" -> Unit
                        else -> error("Unexpected event $event")
                    }
                }
                check(completed > 0)
            }
        } finally {
            transition.acquire(60_000)
            val player = owner
            if (player == null) raw.shutdown() else instrumentation.runOnMainSync {
                try {
                    player.pause()
                    check(!player.holdsWakeLock && !player.isSpeaking)
                    player.stop()
                    check(!player.holdsWakeLock && !player.isSpeaking)
                } finally {
                    player.release()
                }
                check(!player.holdsWakeLock)
            }
        }
    }
}
