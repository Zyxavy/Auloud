package app.auloud.player.tts

import android.content.Context
import android.content.SharedPreferences

/**
 * PW5: [TtsVoiceStore] on framework `SharedPreferences` (no new
 * dependency), sharing the `auloud_settings` file under its own keys.
 * Stored speeds are clamped on read, so a hand-edited value cannot stick
 * the engine at 9x; unknown content falls back to empty/1x.
 *
 * API 24 safe: `SharedPreferences` only.
 */
class PrefsTtsStore(
    private val prefs: SharedPreferences
) : TtsVoiceStore {

    override fun voiceTier(): VoiceTier? =
        VoiceTier.entries.firstOrNull { it.name == prefs.getString(KEY_TIER, null) }

    override fun saveVoicePair(tier: VoiceTier?, narrator: String, dialogue: String) {
        prefs.edit()
            .putString(KEY_TIER, tier?.name)
            .putString(KEY_NARRATOR_VOICE, narrator)
            .putString(KEY_DIALOGUE_VOICE, dialogue)
            .apply()
    }

    override fun measuredSpeeds(): Map<VoiceTier, Float> =
        NEURAL_TIERS.associateWith { prefs.getFloat("tts_probe_v1_$it", -1f) }
            .filterValues { it.isFinite() && it >= 0f }

    override fun saveMeasuredSpeeds(speeds: Map<VoiceTier, Float>) {
        val editor = prefs.edit()
        NEURAL_TIERS.forEach { editor.putFloat("tts_probe_v1_$it", speeds[it] ?: -1f) }
        editor.apply()
    }

    override fun liveDialogueVoices(): LiveDialogueVoices = LiveDialogueVoices(
        enabled = prefs.getBoolean(KEY_LIVE_DIALOGUE_ENABLED, false),
        maleVoiceId = prefs.getString(KEY_LIVE_DIALOGUE_MALE, "").orEmpty(),
        femaleVoiceId = prefs.getString(KEY_LIVE_DIALOGUE_FEMALE, "").orEmpty(),
    )

    fun setLiveDialogueVoices(voices: LiveDialogueVoices) {
        prefs.edit()
            .putBoolean(KEY_LIVE_DIALOGUE_ENABLED, voices.enabled)
            .putString(KEY_LIVE_DIALOGUE_MALE, voices.maleVoiceId)
            .putString(KEY_LIVE_DIALOGUE_FEMALE, voices.femaleVoiceId)
            .apply()
    }

    override fun voiceId(role: TtsRole): String =
        prefs.getString(keyFor(role), "") ?: ""

    override fun setVoiceId(role: TtsRole, voiceId: String) {
        prefs.edit().putString(keyFor(role), voiceId).apply()
    }

    override fun speed(role: TtsRole): Float =
        clampTtsSpeed(prefs.getFloat(speedKeyFor(role), DEFAULT_TTS_SPEED))

    override fun setSpeed(role: TtsRole, speed: Float) {
        prefs.edit().putFloat(speedKeyFor(role), clampTtsSpeed(speed)).apply()
    }

    override fun favoriteVoiceIds(): Set<String> =
        prefs.getStringSet(KEY_FAVORITE_VOICES, emptySet()).orEmpty().toSet()

    override fun setVoiceFavorite(voiceId: String, favorite: Boolean) {
        synchronized(prefs) {
            val current = favoriteVoiceIds()
            val updated = if (favorite) current + voiceId else current - voiceId
            prefs.edit().putStringSet(KEY_FAVORITE_VOICES, updated).apply()
        }
    }

    /** ST6: calibrated live-stream volume (0..1, garbage reads full). */
    override fun streamVolume(role: TtsRole): Float {
        val stored = prefs.getFloat(streamVolumeKeyFor(role), 1.0f)
        if (!stored.isFinite()) return 1.0f
        return stored.coerceIn(0.0f, 1.0f)
    }

    override fun setStreamVolume(role: TtsRole, volume: Float) {
        val clean = if (!volume.isFinite()) 1.0f else volume.coerceIn(0.0f, 1.0f)
        prefs.edit().putFloat(streamVolumeKeyFor(role), clean).apply()
    }

    /** ST6: voice id the calibration above was measured for. */
    override fun streamVolumeVoice(role: TtsRole): String =
        prefs.getString(streamVolumeVoiceKeyFor(role), "") ?: ""

    override fun setStreamVolumeVoice(role: TtsRole, voiceId: String) {
        prefs.edit().putString(streamVolumeVoiceKeyFor(role), voiceId).apply()
    }

    companion object {
        /** Same file as the other settings stores (one prefs file per app). */
        private const val KEY_TIER = "tts_voice_tier"
        private val NEURAL_TIERS = listOf(VoiceTier.Balanced, VoiceTier.High)
        const val PREFS_NAME = "auloud_settings"
        private const val KEY_FAVORITE_VOICES = "tts_favorite_voices"
        private const val KEY_LIVE_DIALOGUE_ENABLED = "tts_live_dialogue_enabled"
        private const val KEY_LIVE_DIALOGUE_MALE = "tts_live_dialogue_male"
        private const val KEY_LIVE_DIALOGUE_FEMALE = "tts_live_dialogue_female"
        const val KEY_NARRATOR_VOICE = "tts_narrator_voice"
        const val KEY_DIALOGUE_VOICE = "tts_dialogue_voice"
        const val KEY_NARRATOR_SPEED = "tts_narrator_speed"
        const val KEY_DIALOGUE_SPEED = "tts_dialogue_speed"
        const val KEY_NARRATOR_STREAM_VOLUME = "tts_narrator_stream_volume"
        const val KEY_DIALOGUE_STREAM_VOLUME = "tts_dialogue_stream_volume"
        const val KEY_NARRATOR_STREAM_VOLUME_VOICE = "tts_narrator_stream_volume_voice"
        const val KEY_DIALOGUE_STREAM_VOLUME_VOICE = "tts_dialogue_stream_volume_voice"

        internal fun affectsLiveVoice(key: String?): Boolean = when (key) {
            KEY_NARRATOR_VOICE, KEY_DIALOGUE_VOICE, KEY_NARRATOR_SPEED, KEY_DIALOGUE_SPEED,
            KEY_LIVE_DIALOGUE_ENABLED, KEY_LIVE_DIALOGUE_MALE, KEY_LIVE_DIALOGUE_FEMALE -> true
            else -> false
        }

        private fun keyFor(role: TtsRole): String = when (role) {
            TtsRole.Narrator -> KEY_NARRATOR_VOICE
            TtsRole.Dialogue -> KEY_DIALOGUE_VOICE
        }

        private fun speedKeyFor(role: TtsRole): String = when (role) {
            TtsRole.Narrator -> KEY_NARRATOR_SPEED
            TtsRole.Dialogue -> KEY_DIALOGUE_SPEED
        }

        private fun streamVolumeKeyFor(role: TtsRole): String = when (role) {
            TtsRole.Narrator -> KEY_NARRATOR_STREAM_VOLUME
            TtsRole.Dialogue -> KEY_DIALOGUE_STREAM_VOLUME
        }

        private fun streamVolumeVoiceKeyFor(role: TtsRole): String = when (role) {
            TtsRole.Narrator -> KEY_NARRATOR_STREAM_VOLUME_VOICE
            TtsRole.Dialogue -> KEY_DIALOGUE_STREAM_VOLUME_VOICE
        }

        fun fromContext(context: Context): PrefsTtsStore =
            PrefsTtsStore(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
    }
}
