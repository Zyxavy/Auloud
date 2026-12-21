package app.auloud.player.tts

enum class VoiceTier(val engine: String?) {
    Automatic(null), Light("system"), Balanced("piper"), High("kitten")
}

data class VoiceOptions(
    val liveIds: Set<String> = emptySet(),
    val speeds: Map<VoiceTier, Float> = emptyMap(),
) {
    val recommended: VoiceTier
        get() = listOf(VoiceTier.Balanced, VoiceTier.High)
            .filter { available(it) && it in speeds }
            .maxByOrNull { speeds.getValue(it) } ?: VoiceTier.Light

    fun resolved(tier: VoiceTier): VoiceTier = if (tier == VoiceTier.Automatic) recommended else tier

    fun available(tier: VoiceTier): Boolean {
        val choice = resolved(tier)
        return (speeds[choice] ?: MIN_SPEED) >= MIN_SPEED &&
            liveIds.any { it.startsWith("${choice.engine}:") }
    }

    companion object {
        const val MIN_SPEED = 1.5f
    }
}
