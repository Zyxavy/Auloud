package app.auloud.player.tts

@Suppress("UNUSED_PARAMETER")
internal fun supportsLocalNeural(abis: List<String>): Boolean = false

@Suppress("UNUSED_PARAMETER")
internal fun eligibleLiveVoiceIds(packs: List<ModelPack>): Set<String> = emptySet()

@Suppress("UNUSED_PARAMETER")
internal fun neuralStreamDriver(
    packs: List<ModelPack>,
    narrator: String,
    dialogue: String,
    muted: Boolean = false,
    speech: BookSpeech? = null,
): NeuralStreamDriver? = null
