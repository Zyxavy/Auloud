package app.auloud.player.playback

/**
 * A2: holds the CPU awake between one streamed chapter ending and the next
 * one speaking (text load, TTS engine connect), when no player lock is held.
 * Idempotent; the timeout bounds a build that never reaches speech.
 */
class StreamGapLock(
    private val acquire: (timeoutMs: Long) -> Unit,
    private val release: () -> Unit,
) {
    private var held = false

    fun begin() {
        if (held) return
        held = true
        acquire(TIMEOUT_MS)
    }

    fun end() {
        if (!held) return
        held = false
        release()
    }

    companion object {
        const val TIMEOUT_MS = 60_000L
    }
}
