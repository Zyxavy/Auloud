package app.auloud.player.playback

/**
 * Pure half of the stream voice warm-up: which System TTS voice names to
 * warm. Google TTS spends about 4 to 5 s loading a voice pipeline the
 * first time it is used, so the reader warms each one before playback
 * needs it. Android glue lives in [VoiceWarmer].
 */
object VoiceWarmLogic {

    /**
     * Distinct system voice names for the narrator and dialogue ids (the
     * same blank-to-[defaultName] rule as the stream), narrator first,
     * minus Piper/Kitten ids and names already in [warmed]. With
     * [skipNarrator] (the stream is starting and loads the narrator voice
     * itself) the narrator's voice is left out, wherever the dialogue
     * role shares it.
     */
    fun voicesToWarm(
        narratorId: String,
        dialogueId: String,
        defaultName: String?,
        warmed: Set<String>,
        skipNarrator: Boolean = false,
    ): List<String> {
        val skipped = if (skipNarrator) StreamRoute.streamVoiceNameOrDefault(narratorId, defaultName) else null
        return listOf(narratorId, dialogueId)
            .mapNotNull { StreamRoute.streamVoiceNameOrDefault(it, defaultName) }
            .distinct()
            .filter { it !in warmed && it != skipped }
    }

    /** Synthesizes each of [names]; one joins [warmed] only once its [synth] returns true, so a cancel leaves none half-done. */
    suspend fun warmEach(names: List<String>, warmed: MutableSet<String>, synth: suspend (String) -> Boolean) {
        for (name in names) {
            if (synth(name)) synchronized(warmed) { warmed += name }
        }
    }
}
