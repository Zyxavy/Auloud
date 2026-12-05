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
    fun nonLocaleIdWithNullTagReturnsId() {
        assertEquals("alba", voiceLabel("alba", null))
    }

    @Test
    fun enginePrefixIsStripped() {
        assertEquals("English (United States) IOM", voiceLabel("system:en-us-x-iom-local", "en-US"))
        assertEquals("alba", voiceLabel("piper:alba", null))
    }

    @Test
    fun localeIsDerivedFromIdWhenTagMissing() {
        assertEquals("English (United States) IOM", voiceLabel("system:en-us-x-iom-local", null))
    }

    @Test
    fun languageSuffixIsDropped() {
        assertEquals("Bangla (Bangladesh)", voiceLabel("bn-bd-language", null))
    }

    @Test
    fun idWithoutDashesShowsLanguageOnly() {
        assertEquals("English (United States)", voiceLabel("alba", "en-US"))
    }
}
