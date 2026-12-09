package app.auloud.player.tts

import app.auloud.player.storage.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * PW5: TTS voice settings store on plain JVM (fake prefs, no Robolectric).
 */
class PrefsTtsStoreTest {

    @Test
    fun experimentalModeDefaultsOffAndRetainsVoiceChoicesWhenDisabled() {
        val prefs = FakeSharedPreferences()
        val store = PrefsTtsStore(prefs)
        assertEquals(LiveDialogueVoices(), store.liveDialogueVoices())
        val enabled = LiveDialogueVoices(true, "system:voice-a", "system:voice-b")
        store.setLiveDialogueVoices(enabled)
        val reopened = PrefsTtsStore(prefs)
        assertEquals(enabled, reopened.liveDialogueVoices())
        reopened.setLiveDialogueVoices(enabled.copy(enabled = false))
        assertEquals(enabled.copy(enabled = false), store.liveDialogueVoices())
    }

    @Test
    fun defaults_areEmptyAnd1x() {
        val store = PrefsTtsStore(FakeSharedPreferences())
        assertEquals("", store.voiceId(TtsRole.Narrator))
        assertEquals("", store.voiceId(TtsRole.Dialogue))
        assertEquals(1.0f, store.speed(TtsRole.Narrator), 0f)
        assertEquals(1.0f, store.speed(TtsRole.Dialogue), 0f)
    }

    @Test
    fun voiceIds_roundTripPerRole() {
        val store = PrefsTtsStore(FakeSharedPreferences())
        store.setVoiceId(TtsRole.Narrator, "kokoro:am_onyx")
        store.setVoiceId(TtsRole.Dialogue, "piper:en_US-lessac-low")
        assertEquals("kokoro:am_onyx", store.voiceId(TtsRole.Narrator))
        assertEquals("piper:en_US-lessac-low", store.voiceId(TtsRole.Dialogue))
    }

    @Test
    fun favorites_persistAcrossStoreInstancesAndKeepNamespacedIds() {
        val prefs = FakeSharedPreferences()
        val first = PrefsTtsStore(prefs)
        val reopened = PrefsTtsStore(prefs)
        assertEquals(emptySet<String>(), first.favoriteVoiceIds())

        first.setVoiceFavorite("system:en-us:voice", true)
        reopened.setVoiceFavorite("piper:en-us:voice", true)
        first.setVoiceFavorite("system:en-us:voice", true)
        assertEquals(setOf("system:en-us:voice", "piper:en-us:voice"), reopened.favoriteVoiceIds())

        reopened.setVoiceFavorite("system:en-us:voice", false)
        assertEquals(setOf("piper:en-us:voice"), first.favoriteVoiceIds())
    }

    @Test
    fun speeds_roundTripPerRole() {
        val store = PrefsTtsStore(FakeSharedPreferences())
        store.setSpeed(TtsRole.Narrator, 1.5f)
        store.setSpeed(TtsRole.Dialogue, 0.75f)
        assertEquals(1.5f, store.speed(TtsRole.Narrator), 0f)
        assertEquals(0.75f, store.speed(TtsRole.Dialogue), 0f)
    }

    @Test
    fun speeds_clampedAndGarbageSanitized() {
        val prefs = FakeSharedPreferences()
        val store = PrefsTtsStore(prefs)
        store.setSpeed(TtsRole.Narrator, 9.0f)
        assertEquals(MAX_TTS_SPEED, store.speed(TtsRole.Narrator), 0f)
        store.setSpeed(TtsRole.Dialogue, 0.1f)
        assertEquals(MIN_TTS_SPEED, store.speed(TtsRole.Dialogue), 0f)
        prefs.edit().putFloat(PrefsTtsStore.KEY_NARRATOR_SPEED, Float.NaN).apply()
        assertEquals(DEFAULT_TTS_SPEED, store.speed(TtsRole.Narrator), 0f)
    }

    @Test
    fun clampTtsSpeed_bounds() {
        assertEquals(0.5f, clampTtsSpeed(0.1f), 0f)
        assertEquals(2.0f, clampTtsSpeed(9.0f), 0f)
        assertEquals(1.0f, clampTtsSpeed(Float.NaN), 0f)
        assertEquals(1.25f, clampTtsSpeed(1.25f), 0f)
    }

    @Test
    fun streamVolumes_defaultFullAndRoundTrip() {
        val store = PrefsTtsStore(FakeSharedPreferences())
        assertEquals(1.0f, store.streamVolume(TtsRole.Narrator), 0f)
        assertEquals("", store.streamVolumeVoice(TtsRole.Dialogue))
        store.setStreamVolume(TtsRole.Dialogue, 0.8f)
        store.setStreamVolumeVoice(TtsRole.Dialogue, "system:dial")
        assertEquals(0.8f, store.streamVolume(TtsRole.Dialogue), 0f)
        assertEquals("system:dial", store.streamVolumeVoice(TtsRole.Dialogue))
    }

    @Test
    fun streamVolumes_clampedAndGarbageSanitized() {
        val prefs = FakeSharedPreferences()
        val store = PrefsTtsStore(prefs)
        store.setStreamVolume(TtsRole.Narrator, 9.0f)
        assertEquals(1.0f, store.streamVolume(TtsRole.Narrator), 0f)
        prefs.edit().putFloat(PrefsTtsStore.KEY_DIALOGUE_STREAM_VOLUME, Float.NaN).apply()
        assertEquals(1.0f, store.streamVolume(TtsRole.Dialogue), 0f)
    }
}
