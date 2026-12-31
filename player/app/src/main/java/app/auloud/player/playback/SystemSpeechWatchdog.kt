package app.auloud.player.playback

import app.auloud.player.tts.MAX_TTS_SPEED
import app.auloud.player.tts.MIN_TTS_SPEED
import app.auloud.player.tts.PauseUtterance
import app.auloud.player.tts.SpeakUtterance
import app.auloud.player.tts.StreamCore
import app.auloud.player.tts.TtsRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main-thread timer for the oldest outstanding System TTS request. */
internal class SystemSpeechWatchdog(
    private val scope: CoroutineScope,
    private val rateFor: (TtsRole) -> Float,
    private val onTimeout: () -> Unit,
) {
    private var timer: Job? = null
    private var headId: String? = null
    private var started = false

    fun cancel() {
        timer?.cancel()
        timer = null
        headId = null
    }

    fun observe(core: StreamCore?) {
        val head = core?.queueHead ?: return cancel()
        if (headId == head.id && started == core.headStarted) return
        cancel()
        headId = head.id
        started = core.headStarted
        // Allow engine startup plus slow reading, even on engines without word callbacks.
        val allowance = when (head) {
            is PauseUtterance -> head.durationMs
            is SpeakUtterance -> {
                val rate = rateFor(head.role).coerceIn(MIN_TTS_SPEED, MAX_TTS_SPEED)
                (head.text.length * 400.0 / rate).toLong()
            }
        }
        timer = scope.launch {
            delay(30_000L + allowance)
            if (core.queueHead !== head || core.status != StreamCore.Status.Playing) return@launch
            onTimeout()
        }
    }
}
