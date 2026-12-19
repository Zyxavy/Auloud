package app.auloud.player.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun measureLiveSpeeds(
    packs: List<ModelPack>,
    liveIds: Set<String>,
): Map<VoiceTier, Float> {
    val results = mutableMapOf<VoiceTier, Float>()
    for (tier in listOf(VoiceTier.Balanced, VoiceTier.High)) {
        val voices = liveIds.sorted().filter { it.startsWith("${tier.engine}:") }
        if (voices.isEmpty()) continue
        currentCoroutineContext().ensureActive()
        val engine = if (tier == VoiceTier.Balanced) SherpaPiperEngine(packs)
            else SherpaKittenEngine(packs, numThreads = 4)
        try {
            suspend fun speak(line: String, index: Int): SynthesizedAudio {
                currentCoroutineContext().ensureActive()
                val voice = requireNotNull(TtsVoice.parse(voices[index % voices.size]))
                return engine.synthesize(line, voice, 1f)
            }
            speak("The harbor was quiet.", 0)
            val start = System.nanoTime()
            var seconds = 0.0
            val lines = listOf("Wait for me.", "A small boat crossed the bay in the afternoon sun.", "Where was the bell?")
            for ((i, line) in lines.withIndex()) {
                val audio = speak(line, i % 2)
                check(audio.sampleRateHz > 0 && audio.samples.any { it.isFinite() && it != 0f })
                seconds += audio.samples.size.toDouble() / audio.sampleRateHz
            }
            results[tier] = (seconds * 1e9 / (System.nanoTime() - start).coerceAtLeast(1)).toFloat()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            results[tier] = 0f
        } catch (_: LinkageError) {
            results[tier] = 0f
        } finally {
            when (engine) {
                is SherpaPiperEngine -> engine.release()
                is SherpaKittenEngine -> engine.release()
            }
        }
    }
    return results
}
