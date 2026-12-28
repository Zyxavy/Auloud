package app.auloud.player.tts

import android.os.Build
import android.os.Process
import java.io.File

internal fun supportsLocalNeural(abis: List<String>): Boolean =
    supportsNeuralAbis(abis)

internal fun eligibleLiveVoiceIds(packs: List<ModelPack>): Set<String> =
    eligibleLiveVoiceIds(packs, processNeuralAbis())

internal fun eligibleLiveVoiceIds(
    packs: List<ModelPack>,
    abis: List<String>,
    policy: NeuralPackPolicy = DEFAULT_NEURAL_PACK_POLICY,
    sha256: (File) -> String? = ::sha256HexOrNull,
): Set<String> = verifyEligibleLiveVoiceIds(packs, abis, policy, sha256)

internal fun neuralStreamDriver(
    packs: List<ModelPack>,
    narrator: String,
    dialogue: String,
    muted: Boolean = false,
    speech: BookSpeech? = null,
): NeuralStreamDriver? = neuralStreamDriver(
    packs = packs,
    narrator = narrator,
    dialogue = dialogue,
    muted = muted,
    abis = processNeuralAbis(),
    speech = speech,
)

internal fun neuralStreamDriver(
    packs: List<ModelPack>,
    narrator: String,
    dialogue: String,
    muted: Boolean = false,
    abis: List<String>,
    policy: NeuralPackPolicy = DEFAULT_NEURAL_PACK_POLICY,
    sha256: (File) -> String? = ::sha256HexOrNull,
    speech: BookSpeech? = null,
): NeuralStreamDriver? {
    if (!supportsLocalNeural(abis)) return null
    if (narrator.startsWith("piper:")) {
        val voiceIds = setOf(narrator, dialogue)
        val specs = voiceIds.map { id -> policy.piper.find { it.voiceId == id } ?: return null }
        val piper = SherpaPiperEngine(packs)
        val engines = specs.associate { spec ->
            val verified = verifySelectedPiperPack(packs, spec, sha256) ?: return null
            if (piper.modelFor(spec.voiceStem)?.absolutePath != verified.model.absolutePath) return null
            spec.voiceId to (speech?.piper(piper, verified) ?: piper)
        }
        val engine = object : TtsEngine by piper {
            override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float) =
                engines.getValue(voice.id).synthesize(text, voice, speed)
        }
        return NeuralStreamDriver(BoundedVoiceEngine(engine, voiceIds), piper::release, muted)
    }
    val narratorSid = parseCanonicalKittenSid(narrator) ?: return null
    val dialogueSid = parseCanonicalKittenSid(dialogue) ?: return null
    if (narratorSid >= policy.kitten.maxSpeakers || dialogueSid >= policy.kitten.maxSpeakers) {
        return null
    }
    val selected = selectKittenPack(packs) ?: return null
    val effectiveSpeakers = minOf(selected.speakerCount, policy.kitten.maxSpeakers)
    if (narratorSid >= effectiveSpeakers || dialogueSid >= effectiveSpeakers) return null
    val verified = verifyKittenPack(selected, policy.kitten, sha256) ?: return null
    val kitten = SherpaKittenEngine(packs, numThreads = 4)
    if (kitten.pack?.model?.absolutePath != verified.pack.model.absolutePath) return null
    val voiceIds = verified.voiceIds
    val offered = kitten.voices().mapTo(HashSet()) { it.id }
    if (narrator !in offered || dialogue !in offered) return null
    val engine = speech?.kitten(kitten, verified) ?: kitten
    return NeuralStreamDriver(BoundedVoiceEngine(engine, voiceIds), kitten::release, muted)
}

private class BoundedVoiceEngine(
    private val delegate: TtsEngine,
    private val allowedIds: Set<String>,
) : TtsEngine {
    override val namespace: String get() = delegate.namespace

    override fun voices(): List<TtsVoice> =
        delegate.voices().filter { it.id in allowedIds }

    override fun unload() {
        delegate.unload()
    }

    override fun capabilities(): TtsCapabilities = delegate.capabilities()

    override suspend fun synthesize(
        text: String,
        voice: TtsVoice,
        speed: Float,
    ): SynthesizedAudio {
        require(voice.id in allowedIds) { "voice ${voice.id} is not eligible for live streaming" }
        return delegate.synthesize(text, voice, speed)
    }
}

private fun processNeuralAbis(): List<String> = resolveProcessNeuralAbis(
    sdkInt = Build.VERSION.SDK_INT,
    is64Bit = { Process.is64Bit() },
    abis64 = { Build.SUPPORTED_64_BIT_ABIS },
    abis32 = { Build.SUPPORTED_32_BIT_ABIS },
    allAbis = { Build.SUPPORTED_ABIS },
)
