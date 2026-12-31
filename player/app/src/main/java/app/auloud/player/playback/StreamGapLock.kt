package app.auloud.player.playback

import android.util.Log

/** The platform lock is authoritative even when it expires during blocking IO. */
class StreamGapLock(
    private val acquire: (timeoutMs: Long) -> Unit,
    private val release: () -> Unit,
    private val isHeld: () -> Boolean,
) {
    fun begin() {
        try {
            if (!isHeld()) acquire(TIMEOUT_MS)
        } catch (error: RuntimeException) {
            Log.w("AuloudPlayback", "gap lock acquire failed: ${error.message}")
        }
    }

    fun end() {
        try {
            if (isHeld()) release()
        } catch (error: RuntimeException) {
            Log.w("AuloudPlayback", "gap lock release failed: ${error.message}")
        }
    }

    companion object {
        const val TIMEOUT_MS = 60_000L
    }
}
