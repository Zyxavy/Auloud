package app.auloud.player.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceLabelsTest {
    @Test
    fun tagAndLocalSuffixShowsLanguageAndVoice() {
        assertEquals("English (United States) SFG", voiceLabel("en-us-x-sfg-local", "en-US"))
    }

    @Test
    fun networkSuffixIsSkipped() {
        assertEquals("English (United States) SFG", voiceLabel("en-us-x-sfg-network", "en-US"))
    }

    @Test
    fun nullTagReturnsId() {
        assertEquals("en-us-x-sfg-local", voiceLabel("en-us-x-sfg-local", null))
    }

    @Test
    fun idWithoutDashesShowsLanguageOnly() {
        assertEquals("English (United States)", voiceLabel("alba", "en-US"))
    }
}
