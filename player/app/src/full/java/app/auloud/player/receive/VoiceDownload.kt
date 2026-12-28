package app.auloud.player.receive

import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.tts.VoiceTier
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

internal enum class VoiceDownload(
    val tier: VoiceTier,
    val pack: VerifiedVoicePackSpec,
    val bytes: Long,
    val digest: String
) {
    Balanced(VoiceTier.Balanced, VerifiedVoicePacks.LESSAC_MEDIUM, 67_230_653,
        "9e3febfacf0abf4270172d2958bcec246032b7e88efc2720840cc80c93de334e"),
    Joe(VoiceTier.Balanced, VerifiedVoicePacks.JOE, 67_169_394,
        "261b903a1fb2ce621e2b5b14233cd41223c3b9f9590f896c11daee4df22d9bd3"),
    High(VoiceTier.High, VerifiedVoicePacks.NANO_FP32, 63_815_222,
        "16092117bfe591ddcd58d078e1454603b8e1caea46f85653b2c2efae76bd883e");

    fun installed(liveIds: Set<String>): Boolean = when (tier) {
        VoiceTier.Balanced -> "piper:${pack.modelFileName.removeSuffix(".onnx")}" in liveIds
        else -> liveIds.any { it.startsWith("${tier.engine}:") }
    }

    val url get() = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/${pack.id}.tar.bz2"
}

internal suspend fun installVoiceDownload(input: InputStream, cache: File, models: File): VoicePackOutcome {
    val archive = File.createTempFile("voice-", ".tar.bz2", cache)
    val invalid = VoicePackOutcome.Failed(listOf("Choose the original Balanced or High download without extracting it."))
    try {
        val limit = VoiceDownload.entries.maxOf { it.bytes }
        archive.outputStream().use { out ->
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > limit) return invalid
                out.write(buffer, 0, count)
            }
        }
        val download = VoiceDownload.entries.singleOrNull { it.bytes == archive.length() } ?: return invalid
        if (ReceivePipeline.sha256Hex(archive) != download.digest) return invalid
        return VoicePackPipeline.installArchive(models.path, FileBundleStorage(), listOf(download.pack)) { dir ->
            archive.inputStream().buffered().use { raw ->
                TarArchiveInputStream(BZip2CompressorInputStream(raw)).use { tar ->
                    VoicePackPipeline.extractGuarded(tar, dir) {
                        tar.nextEntry?.let {
                            if (!it.isDirectory && !it.isFile) throw IOException("Unsupported archive entry")
                            it.name to it.isDirectory
                        }
                    }
                }
            }
        }
    } finally {
        archive.delete()
    }
}
