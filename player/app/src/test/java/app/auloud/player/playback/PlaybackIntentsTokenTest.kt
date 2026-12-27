package app.auloud.player.playback

import android.content.Context
import android.content.Intent
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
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

    @Test
    fun playPdfIntentTargetsPlaybackServiceWithProcessAndPdfTokens() {
        val context = mockk<Context> { every { packageName } returns "app.auloud.player" }
        mockkConstructor(Intent::class)
        try {
            every { anyConstructed<Intent>().setClassName(any<String>(), any<String>()) } answers {
                self as Intent
            }
            every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers {
                self as Intent
            }
            val intent = PlaybackIntents.playPdf(context, "pdf-token-1")
            verify {
                intent.setClassName("app.auloud.player", "app.auloud.player.playback.PlaybackService")
                intent.putExtra(PlaybackIntents.EXTRA_TOKEN, PlaybackIntents.processToken)
                intent.putExtra(PlaybackIntents.EXTRA_PDF_TOKEN, "pdf-token-1")
            }
        } finally {
            unmockkConstructor(Intent::class)
        }
    }
}
