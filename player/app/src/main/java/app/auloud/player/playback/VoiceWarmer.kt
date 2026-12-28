package app.auloud.player.playback

import android.content.Context
import android.os.SystemClock
import app.auloud.player.bundle.Manifest
import app.auloud.player.settings.debugLog
import app.auloud.player.tts.AndroidSystemTtsDriver
import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.PrefsTtsStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Android glue around [VoiceWarmLogic]: synthesizes one word to a temp
 * file per voice on a short-lived TextToSpeech of its own, so the warm-up
 * never plays audio and never touches the stream's speak queue. The
 * pipelines live in the engine's process, so the stream's instance
 * benefits. Not JVM-testable (framework); needs the device.
 */
object VoiceWarmer {

    /** Voices whose warm-up synthesis finished in this process session. */
    private val warmed = mutableSetOf<String>()

    /** Background warm-up; cancelling it (leaving the screen) shuts the instance down. */
    suspend fun warm(context: Context, manifest: Manifest?, skipNarrator: Boolean = false) = withContext(Dispatchers.IO) {
        val voices = try {
            val store = PrefsTtsStore.fromContext(context)
            if (manifest == null) StreamSelection.readGlobal(store).voices else BookVoices.read(manifest, store)
        } catch (_: Exception) {
            return@withContext
        }
        // Preview pages use the global narrator only. Don't preload an unused dialogue voice.
        val dialogue = if (manifest == null) voices.narratorVoiceId else voices.resolvedDialogueVoiceId()
        val ids = listOf(voices.narratorVoiceId, dialogue)
        // Piper/Kitten books never bind the system engine.
        if (ids.none { it.isBlank() || StreamRoute.systemVoiceNameOrNull(it) != null }) {
            return@withContext
        }
        // Both ids explicit: the names are known without a driver.
        if (ids.none { it.isBlank() } &&
            synchronized(warmed) { VoiceWarmLogic.voicesToWarm(ids[0], ids[1], null, warmed, skipNarrator) }.isEmpty()
        ) {
            return@withContext
        }
        val driver = try { AndroidSystemTtsDriver(context) } catch (_: Exception) { return@withContext }
        try {
            var waited = 0
            while (!driver.isReady && waited < 5_000) {
                delay(100L)
                waited += 100
            }
            if (!driver.isReady) return@withContext
            val names = synchronized(warmed) {
                VoiceWarmLogic.voicesToWarm(ids[0], ids[1], driver.defaultVoiceName(), warmed, skipNarrator)
            }
            if (names.isEmpty()) return@withContext
            val out = try { File.createTempFile("voice-warm-", ".wav", context.cacheDir) }
                catch (_: java.io.IOException) { return@withContext }
            try {
                VoiceWarmLogic.warmEach(names, warmed) { name ->
                    debugLog("AuloudStream") { "voice warm start voice=${name}" }
                    val start = SystemClock.elapsedRealtime()
                    val ok = runInterruptible { driver.renderToFile("Hello.", name, 1.0f, out) }
                    if (ok) debugLog("AuloudStream") { "voice warm done voice=${name} in ${SystemClock.elapsedRealtime() - start}ms" }
                    ok
                }
            } finally {
                out.delete()
            }
        } finally {
            driver.shutdown()
        }
    }
}
