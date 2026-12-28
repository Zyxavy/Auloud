package app.auloud.player.tts

import app.auloud.player.BuildConfig
import java.io.File

internal class BookSpeech(private val bookId: String, sessions: SpeechSessions) {
    private val cache = sessions.open(bookId)

    // The live factory already checked the selected files. Rendering can also
    // use arbitrary sideloads, so verify only the engine it actually requests.
    fun forRender(engine: TtsEngine, packs: List<ModelPack>): TtsEngine =
        object : TtsEngine by engine {
            private val verified = mutableMapOf<String, TtsEngine>()

            override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float): SynthesizedAudio {
                val selected = verified.getOrPut(voice.id) {
                    when (engine.namespace) {
                        "piper" -> DEFAULT_NEURAL_PACK_POLICY.piper.find { it.voiceId == voice.id }
                            ?.let { verifySelectedPiperPack(packs, it) }
                            ?.let { piper(engine, it) }
                        "kitten" -> verifySelectedKittenPack(packs)?.let { kitten(engine, it) }
                        else -> null
                    } ?: engine
                }
                return selected.synthesize(text, voice, speed)
            }
        }

    fun piper(engine: TtsEngine, pack: VerifiedPiperPack): TtsEngine =
        cached(engine, pack.dir, pack.spec.modelSha256, pack.spec.tokensSha256)

    fun kitten(engine: TtsEngine, pack: VerifiedKittenPack): TtsEngine =
        cached(engine, pack.pack.dir, NANO_FP32_MODEL_SHA256, NANO_FP32_TOKENS_SHA256, NANO_FP32_VOICES_SHA256)

    private fun cached(engine: TtsEngine, dir: File, vararg files: String): TtsEngine {
        val data = File(dir, PIPER_ESPEAK_DIRNAME)
        val pronunciation = mutableListOf<String>()
        var remainingFiles = 512
        var remainingBytes = 32L * 1024 * 1024
        fun collect(folder: File, depth: Int): Boolean {
            if (depth > 8 || --remainingFiles < 0) return false
            val entries = folder.listFiles()?.sortedBy { it.name } ?: return false
            for (entry in entries) {
                if (entry.isDirectory) {
                    if (!collect(entry, depth + 1)) return false
                } else {
                    remainingBytes -= entry.length()
                    if (--remainingFiles < 0 || remainingBytes < 0) return false
                    pronunciation.add(entry.relativeTo(data).invariantSeparatorsPath)
                    pronunciation.add(sha256HexOrNull(entry) ?: return false)
                }
            }
            return true
        }
        if (!collect(data, 0) || pronunciation.isEmpty()) return engine
        val identity = speechDigest(BuildConfig.SPEECH_ENGINE_VERSION, *files, *pronunciation.toTypedArray())
        return CachedSpeechEngine(engine, cache, bookId, identity)
    }
}
