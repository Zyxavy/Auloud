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

    @Test
    fun displayLabel_addsCodeOnlyWhenLocaleClashes() {
        val iom = TtsVoice("system:en-us-x-iom-local", "system", "en-US")
        val iol = TtsVoice("system:en-us-x-iol-local", "system", "en-US")
        val fr = TtsVoice("system:fr-fr-x-vlf-local", "system", "fr-FR")
        val all = listOf(iom, iol, fr)
        assertEquals("English (United States) IOM", voiceDisplayLabel(iom.id, iom.localeTag, all))
        assertEquals("French (France)", voiceDisplayLabel(fr.id, fr.localeTag, all))
        assertEquals("English (United States)", voiceDisplayLabel(iom.id, iom.localeTag, listOf(iom, fr)))
    }

    @Test
    fun engines_plainNamesAndBeepOnlyInDebug() {
        assertEquals("Android voices", engineDisplayName("system"))
        assertEquals(listOf("system", "piper"), visibleEngines(listOf("beep", "system", "piper"), debug = false))
        assertEquals(3, visibleEngines(listOf("beep", "system", "piper"), debug = true).size)
    }
}
