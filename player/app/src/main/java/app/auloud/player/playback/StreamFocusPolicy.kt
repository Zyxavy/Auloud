package app.auloud.player.playback

import android.media.AudioManager

/**
 * A3: pure audio-focus decision for the stream player (JVM-tested).
 * Duck on a can-duck loss, pause on a transient loss and resume on gain,
 * pause for good on a permanent loss.
 */
class StreamFocusPolicy {
    enum class Action { None, Duck, Unduck, Pause, PauseForGood, Resume }

    private var pausedForFocus = false
    private var ducked = false

    /** Forget any pending resume (user pause, stop, new start). */
    fun reset() {
        pausedForFocus = false
        ducked = false
    }

    /** Utterance volume multiplier while ducked. */
    val volumeFactor: Float get() = if (ducked) DUCK_VOLUME else 1.0f

    fun onChange(change: Int, playing: Boolean): Action = when (change) {
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
            if (playing) { ducked = true; Action.Duck } else Action.None
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
            if (playing) { pausedForFocus = true; ducked = false; Action.Pause } else Action.None
        AudioManager.AUDIOFOCUS_LOSS -> {
            pausedForFocus = false
            ducked = false
            if (playing) Action.PauseForGood else Action.None
        }
        AudioManager.AUDIOFOCUS_GAIN -> when {
            pausedForFocus -> { reset(); Action.Resume }
            ducked -> { ducked = false; Action.Unduck }
            else -> Action.None
        }
        else -> Action.None
    }

    companion object {
        const val DUCK_VOLUME = 0.3f
    }
}
