package app.auloud.player.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackIntentsTokenTest {

    @Test
    fun missingOrWrongTokenIsRejected() {
        assertFalse(PlaybackIntents.isTrustedToken(null))
        assertFalse(PlaybackIntents.isTrustedToken(""))
        assertFalse(PlaybackIntents.isTrustedToken("guess"))
    }

    @Test
    fun theProcessTokenIsAccepted() {
        assertTrue(PlaybackIntents.isTrustedToken(PlaybackIntents.processToken))
    }
}
