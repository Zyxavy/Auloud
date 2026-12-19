package app.auloud.player.tts

import java.io.File
import java.io.IOException
import java.security.MessageDigest

// P3 measured these models. A Kitten speaker ID alone does not identify the model.
private const val NANO_FP32 = "2174dbf67b58b7b50d7b65294f89c2c53c172834533519b853c579879a04cc22"
private const val LESSAC_MEDIUM = "4ba07d8549906668ee855fd9abf9faf66c5db74742712ff026a159f7277fca9f"

internal fun neuralStreamDriver(
    packs: List<ModelPack>,
    narrator: String,
    dialogue: String,
    muted: Boolean = false,
): NeuralStreamDriver? {
    val engine: TtsEngine
    val release: () -> Unit
    when {
        narrator == "piper:en_US-lessac-medium" && dialogue == narrator -> {
            val piper = SherpaPiperEngine(packs)
            val model = piper.modelFor(narrator.substringAfter(':')) ?: return null
            if (!model.matchesModel(LESSAC_MEDIUM)) return null
            engine = piper
            release = piper::release
        }
        narrator.startsWith("kitten:") && dialogue.startsWith("kitten:") -> {
            val kitten = SherpaKittenEngine(packs, numThreads = 4)
            val model = kitten.pack?.model ?: return null
            if (!model.matchesModel(NANO_FP32)) return null
            engine = kitten
            release = kitten::release
        }
        else -> return null
    }
    val ids = engine.voices().map { it.id }
    if (narrator !in ids || dialogue !in ids) return null
    return NeuralStreamDriver(engine, release, muted)
}

private fun File.matchesModel(expected: String): Boolean = try {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val size = stream.read(buffer)
            if (size < 0) break
            digest.update(buffer, 0, size)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) } == expected
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
