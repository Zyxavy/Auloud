package app.auloud.player.render

import android.content.Context
import android.os.PowerManager
import android.util.Log

internal class RenderWakeLock(context: Context) {
    private val wakeLock: PowerManager.WakeLock?

    init {
        wakeLock = try {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Auloud:Render").apply {
                setReferenceCounted(false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "wake lock unavailable: ${e.message}")
            null
        }
    }

    /**
     * Acquires the partial wake lock for active rendering.
     *
     * The `WakelockTimeout` lint check wants an acquire timeout, but a
     * fixed timeout cannot cover multi-hour renders: the lock is instead
     * held only while the loop runs and released on every exit path
     * (pause, finish, cancel, error, task-removed, destroy), each logged.
     */
    @android.annotation.SuppressLint("WakelockTimeout")
    fun acquire() {
        try {
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire()
                Log.i(TAG, "wake lock acquired")
            }
        } catch (e: Exception) {
            Log.w(TAG, "wake acquire failed: ${e.message}")
        }
    }

    fun release(reason: String) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.i(TAG, "wake lock released ($reason)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "wake release failed: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "AuloudRender"
    }
}
