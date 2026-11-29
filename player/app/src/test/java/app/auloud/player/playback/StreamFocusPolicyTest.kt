package app.auloud.player.playback

import android.media.AudioManager
import app.auloud.player.playback.StreamFocusPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamFocusPolicyTest {

    private val policy = StreamFocusPolicy()

    @Test
    fun duckThenGainRestoresVolume() {
        assertEquals(Action.Duck, policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true))
        assertEquals(Action.Unduck, policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = true))
    }

    @Test
    fun volumeFactorFollowsDuckAndClearsOnPauseOrReset() {
        assertEquals(1.0f, policy.volumeFactor)
        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true)
        assertEquals(StreamFocusPolicy.DUCK_VOLUME, policy.volumeFactor)
        policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = true)
        assertEquals(1.0f, policy.volumeFactor)

        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true)
        policy.onChange(AudioManager.AUDIOFOCUS_LOSS, playing = true)
        assertEquals(1.0f, policy.volumeFactor)

        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true)
        policy.reset()
        assertEquals(1.0f, policy.volumeFactor)

        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, playing = true)
        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true)
        assertEquals(1.0f, policy.volumeFactor)
    }

    @Test
    fun transientLossPausesAndGainResumes() {
        assertEquals(Action.Pause, policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true))
        assertEquals(Action.Resume, policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = false))
    }

    @Test
    fun permanentLossPausesForGood() {
        assertEquals(Action.PauseForGood, policy.onChange(AudioManager.AUDIOFOCUS_LOSS, playing = true))
        assertEquals(Action.None, policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = false))
    }

    @Test
    fun lossAfterTransientCancelsTheResume() {
        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true)
        policy.onChange(AudioManager.AUDIOFOCUS_LOSS, playing = false)
        assertEquals(Action.None, policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = false))
    }

    @Test
    fun gainWithoutPriorLossDoesNothing() {
        assertEquals(Action.None, policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = true))
    }

    @Test
    fun userPauseForgetsPendingResume() {
        policy.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing = true)
        policy.reset()
        assertEquals(Action.None, policy.onChange(AudioManager.AUDIOFOCUS_GAIN, playing = false))
    }
}
