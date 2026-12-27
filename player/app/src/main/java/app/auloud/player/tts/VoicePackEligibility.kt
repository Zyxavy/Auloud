package app.auloud.player.tts

import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal const val PIPER_LESSAC_STEM = "en_US-lessac-medium"
internal const val PIPER_LESSAC_VOICE_ID = "piper:$PIPER_LESSAC_STEM"
internal const val PIPER_TOKENS_FILENAME = "tokens.txt"
internal const val PIPER_ESPEAK_DIRNAME = "espeak-ng-data"

// P3 verified originals from logs/p3/packs (piper and nano-fp32).
internal const val LESSAC_MEDIUM_MODEL_SHA256 =
    "4ba07d8549906668ee855fd9abf9faf66c5db74742712ff026a159f7277fca9f"
internal const val LESSAC_MEDIUM_TOKENS_SHA256 =
    "87c8ef66eae5473ed0cc0366b3964c736ca6c5f676c979522ea31234e47430b9"

internal const val NANO_FP32_MODEL_SHA256 =
    "2174dbf67b58b7b50d7b65294f89c2c53c172834533519b853c579879a04cc22"
internal const val NANO_FP32_TOKENS_SHA256 =
    "934a4188addc7665dd3410256bb622169242357fbb99d840d9351209b486dabb"
internal const val NANO_FP32_VOICES_SHA256 =
    "d520519c4a3519d44fcfcd943ed0b1e3c5da5cee0eea501d922fac1a93cd24dc"
internal const val NANO_FP32_SPEAKER_COUNT = LEGACY_SPEAKER_COUNT

internal val SUPPORTED_NEURAL_ABIS: Set<String> = setOf("arm64-v8a", "armeabi-v7a")

internal data class PiperPackSpec(
    val voiceStem: String = PIPER_LESSAC_STEM,
    val modelSha256: String = LESSAC_MEDIUM_MODEL_SHA256,
    val tokensSha256: String = LESSAC_MEDIUM_TOKENS_SHA256,
) {
    val voiceId: String get() = "piper:$voiceStem"
}

internal data class KittenPackSpec(
    val modelSha256: String = NANO_FP32_MODEL_SHA256,
    val tokensSha256: String = NANO_FP32_TOKENS_SHA256,
    val voicesSha256: String = NANO_FP32_VOICES_SHA256,
    val maxSpeakers: Int = NANO_FP32_SPEAKER_COUNT,
)

internal val JOE_MEDIUM = PiperPackSpec(
    voiceStem = "en_US-joe-medium",
    modelSha256 = "5c262f54364ad8c75e5c536c2fba9a54a7375b605fcb14a3876013247a1caa6c",
    tokensSha256 = "da19d3f9a439574f66c072baafced1d1c79f42d8c5981619ea9274a7ab0dbba5",
)

internal data class NeuralPackPolicy(
    val piper: List<PiperPackSpec> = listOf(PiperPackSpec(), JOE_MEDIUM),
    val kitten: KittenPackSpec = KittenPackSpec(),
)

internal val DEFAULT_NEURAL_PACK_POLICY = NeuralPackPolicy()

internal data class VerifiedPiperPack(
    val dir: File,
    val model: File,
    val spec: PiperPackSpec,
) {
    val voiceId get() = spec.voiceId
}

internal data class VerifiedKittenPack(
    val pack: KittenPack,
    val speakerCount: Int,
) {
    val voiceIds: Set<String>
        get() = buildSet(speakerCount) {
            for (sid in 0 until speakerCount) add(kittenVoiceId(sid))
        }
}

internal fun supportsNeuralAbis(abis: List<String>): Boolean =
    abis.any { it in SUPPORTED_NEURAL_ABIS }

internal fun resolveProcessNeuralAbis(
    sdkInt: Int,
    is64Bit: () -> Boolean,
    abis64: () -> Array<String>?,
    abis32: () -> Array<String>?,
    allAbis: () -> Array<String>?,
): List<String> {
    val bitnessAbis = try {
        if (is64Bit()) abis64() else abis32()
    } catch (_: Throwable) {
        null
    }
    if (bitnessAbis != null) return bitnessAbis.toList()
    val deviceAbis = try {
        allAbis()
    } catch (_: Throwable) {
        null
    }
    if (deviceAbis != null) return deviceAbis.toList()
    if (sdkInt > 0) return emptyList()
    return listOf("arm64-v8a")
}

internal fun parseCanonicalKittenSid(voiceId: String): Int? {
    if (!voiceId.startsWith("$KITTEN_NAMESPACE:")) return null
    val raw = voiceId.substringAfter(':')
    val sid = raw.toIntOrNull() ?: return null
    if (sid < 0 || voiceId != kittenVoiceId(sid)) return null
    return sid
}

internal fun verifySelectedPiperPack(
    packs: List<ModelPack>,
    spec: PiperPackSpec = PiperPackSpec(),
    sha256: (File) -> String? = ::sha256HexOrNull,
): VerifiedPiperPack? {
    val selected = selectPiperPack(packs, spec.voiceStem) ?: return null
    if (!hasNonEmptyEspeakData(selected.espeakDir)) return null
    if (sha256(selected.tokens) != spec.tokensSha256) return null
    if (sha256(selected.model) != spec.modelSha256) return null
    return VerifiedPiperPack(selected.dir, selected.model, spec)
}

internal fun verifyKittenPack(
    selected: KittenPack,
    spec: KittenPackSpec = DEFAULT_NEURAL_PACK_POLICY.kitten,
    sha256: (File) -> String? = ::sha256HexOrNull,
): VerifiedKittenPack? {
    val speakerCount = minOf(selected.speakerCount, spec.maxSpeakers)
    if (speakerCount <= 0) return null
    val dir = selected.dir
    if (!hasNonEmptyEspeakData(File(dir, KITTEN_ESPEAK_DIRNAME))) return null
    if (sha256(File(dir, KITTEN_TOKENS_FILENAME)) != spec.tokensSha256) return null
    if (sha256(File(dir, KITTEN_VOICES_FILENAME)) != spec.voicesSha256) return null
    if (sha256(selected.model) != spec.modelSha256) return null
    return VerifiedKittenPack(selected, speakerCount)
}

internal fun verifySelectedKittenPack(
    packs: List<ModelPack>,
    spec: KittenPackSpec = DEFAULT_NEURAL_PACK_POLICY.kitten,
    sha256: (File) -> String? = ::sha256HexOrNull,
): VerifiedKittenPack? {
    val selected = selectKittenPack(packs) ?: return null
    return verifyKittenPack(selected, spec, sha256)
}

internal fun verifyEligibleLiveVoiceIds(
    packs: List<ModelPack>,
    abis: List<String>,
    policy: NeuralPackPolicy = DEFAULT_NEURAL_PACK_POLICY,
    sha256: (File) -> String? = ::sha256HexOrNull,
): Set<String> {
    if (!supportsNeuralAbis(abis)) return emptySet()
    val out = LinkedHashSet<String>()
    policy.piper.mapNotNullTo(out) { verifySelectedPiperPack(packs, it, sha256)?.voiceId }
    verifySelectedKittenPack(packs, policy.kitten, sha256)?.let { out.addAll(it.voiceIds) }
    return out
}

// Mirrors SherpaKittenEngine's selection rule: first complete detectKittenPack wins.
internal fun selectKittenPack(packs: List<ModelPack>): KittenPack? =
    packs.firstNotNullOfOrNull { pack ->
        if (pack.dirPath.isBlank()) return@firstNotNullOfOrNull null
        val dir = File(pack.dirPath)
        try {
            if (!dir.isDirectory) return@firstNotNullOfOrNull null
            detectKittenPack(dir)
        } catch (_: SecurityException) {
            null
        }
    }

private data class SelectedPiperPack(
    val dir: File,
    val model: File,
    val tokens: File,
    val espeakDir: File,
)

// Mirrors SherpaPiperEngine's selection rule: skip Kitten-layout folders,
// require tokens.txt, espeak-ng-data dir and <stem>.onnx, last pack wins.
private fun selectPiperPack(packs: List<ModelPack>, voiceStem: String): SelectedPiperPack? {
    var selected: SelectedPiperPack? = null
    for (pack in packs) {
        if (pack.dirPath.isBlank()) continue
        val dir = File(pack.dirPath)
        try {
            if (!dir.isDirectory) continue
            if (File(dir, KITTEN_VOICES_FILENAME).isFile || File(dir, KITTEN_PACK_FILENAME).isFile) {
                continue
            }
            val tokens = File(dir, PIPER_TOKENS_FILENAME)
            val espeakDir = File(dir, PIPER_ESPEAK_DIRNAME)
            if (!tokens.isFile || !espeakDir.isDirectory) continue
            if (voiceStem !in pack.voices) continue
            val model = File(dir, "$voiceStem.onnx")
            if (!model.isFile) continue
            selected = SelectedPiperPack(dir, model, tokens, espeakDir)
        } catch (_: SecurityException) {
            continue
        }
    }
    return selected
}

private fun hasNonEmptyEspeakData(dir: File): Boolean = try {
    dir.isDirectory && hasNonEmptyFile(dir, maxDepth = 4)
} catch (_: SecurityException) {
    false
}

private fun hasNonEmptyFile(dir: File, maxDepth: Int): Boolean {
    val children = dir.listFiles() ?: return false
    for (child in children) {
        if (child.isFile && child.length() > 0L) return true
    }
    if (maxDepth <= 0) return false
    for (child in children) {
        if (child.isDirectory && hasNonEmptyFile(child, maxDepth - 1)) return true
    }
    return false
}

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

internal fun sha256HexOrNull(file: File): String? = try {
    if (!file.isFile) {
        null
    } else {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        val bytes = digest.digest()
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0f]
        }
        String(chars)
    }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}
