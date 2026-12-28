package app.auloud.player.receive

import app.auloud.player.tts.JOE_MEDIUM
import app.auloud.player.tts.LESSAC_MEDIUM_MODEL_SHA256
import app.auloud.player.tts.LESSAC_MEDIUM_TOKENS_SHA256
import app.auloud.player.tts.NANO_FP32_MODEL_SHA256
import app.auloud.player.tts.NANO_FP32_TOKENS_SHA256
import app.auloud.player.tts.NANO_FP32_VOICES_SHA256
import app.auloud.player.ingest.ImportLocks
import app.auloud.player.storage.BundleStorage
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.zip.ZipInputStream

/** Expected byte length and lowercase SHA-256 hex digest of one verified pack file. */
data class VerifiedFileSpec(
    val sizeBytes: Long,
    val sha256: String
)

/**
 * Verified voice pack specification allowed over LAN (`POST /voice-pack`).
 *
 * Every inference file (model, tokens, optional voices table, and the full
 * `espeak-ng-data/` tree) plus any optional upstream metadata file must match
 * exact digests before the pack is moved into internal `Auloud/models/<id>`.
 */
data class VerifiedVoicePackSpec(
    val id: String,
    val displayName: String,
    val modelFileName: String,
    val requiredFiles: Map<String, VerifiedFileSpec>,
    val optionalFiles: Map<String, VerifiedFileSpec> = emptyMap(),
    val espeakFileCount: Int,
    val espeakTotalBytes: Long,
    val espeakCanonicalSha256: String
)

/**
 * Known P3-verified packs (measured in `docs/perf/player-p3.md`, hashed from
 * `logs/p3/packs/{piper,nano-fp32}`). Pure Kotlin + `java.security`: API 24
 * safe and JVM-testable.
 */
object VerifiedVoicePacks {

    const val ESPEAK_DATA_DIR = "espeak-ng-data"

    // Shared byte-identical espeak-ng-data tree across both P3 packs.
    const val P3_ESPEAK_FILE_COUNT = 355
    const val P3_ESPEAK_TOTAL_BYTES = 17_991_651L
    const val P3_ESPEAK_CANONICAL_SHA256 =
        "4fe5efbea8825c8efbbf21f2a8edc02595f1584f38426253106e418fab29021a"

    val LESSAC_MEDIUM = VerifiedVoicePackSpec(
        id = "vits-piper-en_US-lessac-medium",
        displayName = "Piper Lessac Medium",
        modelFileName = "en_US-lessac-medium.onnx",
        requiredFiles = mapOf(
            "en_US-lessac-medium.onnx" to VerifiedFileSpec(
                sizeBytes = 63_149_198L,
                sha256 = LESSAC_MEDIUM_MODEL_SHA256
            ),
            "tokens.txt" to VerifiedFileSpec(
                sizeBytes = 921L,
                sha256 = LESSAC_MEDIUM_TOKENS_SHA256
            )
        ),
        optionalFiles = mapOf(
            "en_US-lessac-medium.onnx.json" to VerifiedFileSpec(
                sizeBytes = 4_885L,
                sha256 = "efe19c417bed055f2d69908248c6ba650fa135bc868b0e6abb3da181dab690a0"
            ),
            "MODEL_CARD" to VerifiedFileSpec(
                sizeBytes = 351L,
                sha256 = "ce49eb457742208166d399a40cdec2c7fa9db77960930031564ab56f12882645"
            )
        ),
        espeakFileCount = P3_ESPEAK_FILE_COUNT,
        espeakTotalBytes = P3_ESPEAK_TOTAL_BYTES,
        espeakCanonicalSha256 = P3_ESPEAK_CANONICAL_SHA256
    )

    val JOE = VerifiedVoicePackSpec(
        id = "vits-piper-${JOE_MEDIUM.voiceStem}",
        displayName = "Piper Joe Medium",
        modelFileName = "${JOE_MEDIUM.voiceStem}.onnx",
        requiredFiles = mapOf(
            "${JOE_MEDIUM.voiceStem}.onnx" to VerifiedFileSpec(63_149_198L, JOE_MEDIUM.modelSha256),
            "tokens.txt" to VerifiedFileSpec(899L, JOE_MEDIUM.tokensSha256)
        ),
        optionalFiles = mapOf(
            "${JOE_MEDIUM.voiceStem}.onnx.json" to VerifiedFileSpec(
                4_794L, "3d6d5410b3795cb1950595247ef8f06190719e6fdbfa3a2356d8ec368e1aad33"
            ),
            "MODEL_CARD" to VerifiedFileSpec(
                280L, "d38223ba9381592ee7aeee49da1b61047121db1ad1761973ce0b88ff3e14041b"
            )
        ),
        espeakFileCount = P3_ESPEAK_FILE_COUNT,
        espeakTotalBytes = P3_ESPEAK_TOTAL_BYTES,
        espeakCanonicalSha256 = P3_ESPEAK_CANONICAL_SHA256
    )

    val NANO_FP32 = VerifiedVoicePackSpec(
        id = "kitten-nano-en-v0_8-fp32",
        displayName = "Kitten Nano FP32",
        modelFileName = "model.fp32.onnx",
        requiredFiles = mapOf(
            "model.fp32.onnx" to VerifiedFileSpec(
                sizeBytes = 56_768_002L,
                sha256 = NANO_FP32_MODEL_SHA256
            ),
            "voices.bin" to VerifiedFileSpec(
                sizeBytes = 3_276_800L,
                sha256 = NANO_FP32_VOICES_SHA256
            ),
            "tokens.txt" to VerifiedFileSpec(
                sizeBytes = 1_064L,
                sha256 = NANO_FP32_TOKENS_SHA256
            )
        ),
        optionalFiles = mapOf(
            "LICENSE" to VerifiedFileSpec(
                sizeBytes = 11_358L,
                sha256 = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
            ),
            "README.md" to VerifiedFileSpec(
                sizeBytes = 796L,
                sha256 = "e8751a029481521364265c7c95acf0394fa3580671f19e99c1e9ce51c74ba9d6"
            )
        ),
        espeakFileCount = P3_ESPEAK_FILE_COUNT,
        espeakTotalBytes = P3_ESPEAK_TOTAL_BYTES,
        espeakCanonicalSha256 = P3_ESPEAK_CANONICAL_SHA256
    )

    val P3_CATALOG: List<VerifiedVoicePackSpec> = listOf(LESSAC_MEDIUM, JOE, NANO_FP32)

    internal data class ExtractedFile(
        val relPath: String,
        val sizeBytes: Long,
        val sha256: String
    )

    internal sealed interface ValidationResult {
        data class Valid(val spec: VerifiedVoicePackSpec) : ValidationResult
        data class Invalid(val problem: String) : ValidationResult
    }

    /**
     * Canonical SHA-256 of a file set: UTF-8 lines of
     * `<relPath>\0<sizeBytes>\0<sha256>\n` sorted by `<relPath>`.
     */
    internal fun canonicalTreeDigest(entries: Collection<ExtractedFile>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (entry in entries.sortedBy { it.relPath }) {
            val line = "${entry.relPath}\u0000${entry.sizeBytes}\u0000${entry.sha256}\n"
            digest.update(line.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    internal fun validate(
        files: Map<String, ExtractedFile>,
        dirs: Set<String>,
        catalog: List<VerifiedVoicePackSpec> = P3_CATALOG
    ): ValidationResult {
        if (files.isEmpty()) {
            return ValidationResult.Invalid("voice-pack.zip: empty-zip: no files in archive")
        }
        for (dir in dirs.sorted()) {
            val prefix = "$dir/"
            if (files.keys.none { it.startsWith(prefix) }) {
                return ValidationResult.Invalid(
                    "voice-pack.zip: unexpected-dir: empty or unexpected directory $dir"
                )
            }
        }
        val onnxFiles = files.keys
            .filter { it.endsWith(".onnx", ignoreCase = true) }
            .sorted()
        if (onnxFiles.isEmpty()) {
            return ValidationResult.Invalid(
                "voice-pack.zip: missing-model: archive has no .onnx model file"
            )
        }
        if (onnxFiles.size > 1) {
            return ValidationResult.Invalid(
                "voice-pack.zip: extra-model: expected one .onnx model, found ${onnxFiles.joinToString(", ")}"
            )
        }
        val modelPath = onnxFiles.single()
        if ('/' in modelPath) {
            return ValidationResult.Invalid(
                "voice-pack.zip: unexpected-file: model must sit at the pack root ($modelPath)"
            )
        }
        val spec = catalog.firstOrNull { it.modelFileName == modelPath }
            ?: return ValidationResult.Invalid(
                "voice-pack.zip: unsupported-pack: $modelPath is not a verified P3 voice pack"
            )
        val modelEntry = files.getValue(modelPath)
        val expectedModel = spec.requiredFiles[modelPath]
        if (expectedModel == null || !matchesSpec(modelEntry, expectedModel)) {
            return ValidationResult.Invalid(
                "voice-pack.zip: unverified-model: $modelPath does not match verified P3 digest"
            )
        }

        val espeakPrefix = "$ESPEAK_DATA_DIR/"
        val espeakFiles = mutableListOf<ExtractedFile>()
        val topFiles = linkedMapOf<String, ExtractedFile>()
        for ((rel, entry) in files) {
            if (rel.startsWith(espeakPrefix)) {
                espeakFiles.add(entry)
            } else {
                topFiles[rel] = entry
            }
        }

        val allowedTop = spec.requiredFiles.keys + spec.optionalFiles.keys
        val unexpected = topFiles.keys.filter { it !in allowedTop }.sorted()
        if (unexpected.isNotEmpty()) {
            return ValidationResult.Invalid(
                "voice-pack.zip: unexpected-file: ${unexpected.first()} is not part of ${spec.id}"
            )
        }

        for ((rel, expected) in spec.requiredFiles) {
            val actual = topFiles[rel]
                ?: return ValidationResult.Invalid(
                    "voice-pack.zip: missing-file: missing required file $rel"
                )
            if (!matchesSpec(actual, expected)) {
                return ValidationResult.Invalid(
                    "voice-pack.zip: bad-digest: $rel failed verification for ${spec.id}"
                )
            }
        }

        for ((rel, expected) in spec.optionalFiles) {
            val actual = topFiles[rel] ?: continue
            if (!matchesSpec(actual, expected)) {
                return ValidationResult.Invalid(
                    "voice-pack.zip: bad-digest: $rel failed verification for ${spec.id}"
                )
            }
        }

        if (espeakFiles.isEmpty()) {
            return ValidationResult.Invalid(
                "voice-pack.zip: missing-file: missing $ESPEAK_DATA_DIR"
            )
        }
        val espeakBytes = espeakFiles.sumOf { it.sizeBytes }
        if (espeakFiles.size != spec.espeakFileCount ||
            espeakBytes != spec.espeakTotalBytes ||
            canonicalTreeDigest(espeakFiles) != spec.espeakCanonicalSha256
        ) {
            return ValidationResult.Invalid(
                "voice-pack.zip: bad-espeak-data: $ESPEAK_DATA_DIR failed verification for ${spec.id}"
            )
        }

        return ValidationResult.Valid(spec)
    }

    private fun matchesSpec(actual: ExtractedFile, expected: VerifiedFileSpec): Boolean =
        actual.sizeBytes == expected.sizeBytes &&
            actual.sha256.equals(expected.sha256, ignoreCase = true)
}

sealed interface VoicePackOutcome {
    data class Installed(
        val packId: String,
        val displayName: String
    ) : VoicePackOutcome

    data class Duplicate(
        val packId: String,
        val displayName: String
    ) : VoicePackOutcome

    data class Failed(val problems: List<String>) : VoicePackOutcome
}

/**
 * Landing path for LAN-pushed verified voice packs (`POST /voice-pack`).
 *
 * Flow: verify zip SHA-256, extract bounded into `<modelsRoot>/.staging/tmp-*`
 * while hashing every file in one pass, reject traversal, duplicate paths,
 * extra models, and unexpected files, verify every inference file (including
 * `espeak-ng-data/`) against [VerifiedVoicePacks.P3_CATALOG], then atomically
 * install into `<modelsRoot>/<spec.id>` under a per-pack lock.
 *
 * Staging lives at depth 2 inside `<modelsRoot>/.staging/` so `ModelPacks.scan`
 * (depth 1) never sees in-flight unpacks, and `renameTo` stays on
 * the same volume as `<modelsRoot>/<spec.id>`.
 */
object VoicePackPipeline {

    /** Verified P3 packs have ~398 entries including directories; cap strictly. */
    const val MAX_ZIP_ENTRIES = 512

    /** Verified P3 packs unpack to ~78-81 MB; cap strictly at 128 MiB. */
    const val MAX_TOTAL_BYTES = 128L * 1024L * 1024L

    /** Declared HTTP upload cap for `POST /voice-pack` (128 MiB). */
    const val MAX_UPLOAD_BYTES = 128L * 1024L * 1024L

    /** Depth-2 staging dir inside `Auloud/models` (invisible to depth-1 `ModelPacks.scan`). */
    const val STAGING_DIR_NAME = ".staging"
    const val TEMP_PREFIX = "tmp-"

    private const val BUFFER_SIZE = 8192
    private const val LOCK_PREFIX = "voice-pack:"

    suspend fun receive(
        zipFile: File,
        claimedSha256: String?,
        modelsRoot: String,
        storage: BundleStorage,
        catalog: List<VerifiedVoicePackSpec> = VerifiedVoicePacks.P3_CATALOG
    ): VoicePackOutcome {
        if (claimedSha256.isNullOrBlank()) {
            return VoicePackOutcome.Failed(
                listOf("voice-pack.zip: missing-sha256: the X-Sha256 header is required")
            )
        }
        val actual = ReceivePipeline.sha256Hex(zipFile)
            ?: return VoicePackOutcome.Failed(
                listOf("voice-pack.zip: unreadable: cannot read the received file")
            )
        if (!actual.equals(claimedSha256.trim(), ignoreCase = true)) {
            return VoicePackOutcome.Failed(
                listOf("voice-pack.zip: hash-mismatch: sha256 does not match (resend the voice pack)")
            )
        }

        return installArchive(modelsRoot, storage, catalog) { unzipGuarded(zipFile, it) }
    }

    internal suspend fun installArchive(
        modelsRoot: String,
        storage: BundleStorage,
        catalog: List<VerifiedVoicePackSpec>,
        unpack: (File) -> ExtractedArchive
    ): VoicePackOutcome {
        val modelsDir = File(modelsRoot)
        if (File(modelsDir, "manifest.json").isFile) {
            return VoicePackOutcome.Failed(
                listOf("voice-pack.zip: unsafe-target: models path contains a book manifest")
            )
        }
        if (modelsDir.exists() && !modelsDir.isDirectory) {
            return VoicePackOutcome.Failed(
                listOf("voice-pack.zip: unsafe-target: models path is not a directory")
            )
        }
        val stagingDir = File(modelsDir, STAGING_DIR_NAME)
        if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
            return VoicePackOutcome.Failed(
                listOf("voice-pack.zip: storage-error: cannot create models staging directory")
            )
        }

        val tempDir = File(stagingDir, TEMP_PREFIX + ReceivePipeline.randomHex())
        if (!tempDir.mkdir()) {
            return VoicePackOutcome.Failed(listOf("Cannot create a private directory for this upload."))
        }
        try {
            val extracted = try {
                unpack(tempDir)
            } catch (e: IOException) {
                return VoicePackOutcome.Failed(
                    listOf(e.message ?: "voice-pack.zip: bad-zip: cannot unpack the voice pack")
                )
            }

            val unwrapped = unwrapRoot(tempDir, extracted)
            val spec = when (
                val verdict = VerifiedVoicePacks.validate(unwrapped.files, unwrapped.dirs, catalog)
            ) {
                is VerifiedVoicePacks.ValidationResult.Valid -> verdict.spec
                is VerifiedVoicePacks.ValidationResult.Invalid ->
                    return VoicePackOutcome.Failed(listOf(verdict.problem))
            }

            return ImportLocks.withBookLock(LOCK_PREFIX + spec.id) {
                install(
                    modelsDir = modelsDir,
                    packDir = unwrapped.packDir,
                    spec = spec,
                    incomingFiles = unwrapped.files,
                    storage = storage
                )
            }
        } finally {
            storage.deleteRecursively(tempDir.path)
        }
    }

    private fun install(
        modelsDir: File,
        packDir: File,
        spec: VerifiedVoicePackSpec,
        incomingFiles: Map<String, VerifiedVoicePacks.ExtractedFile>,
        storage: BundleStorage
    ): VoicePackOutcome {
        val finalDir = File(modelsDir, spec.id)
        if (finalDir.exists()) {
            return if (samePackFiles(finalDir, incomingFiles)) {
                VoicePackOutcome.Duplicate(spec.id, spec.displayName)
            } else {
                VoicePackOutcome.Failed(listOf("${spec.id}: a different folder already exists. Move it before retrying."))
            }
        }
        return try {
            storage.movePath(packDir.path, finalDir.path)
            VoicePackOutcome.Installed(spec.id, spec.displayName)
        } catch (e: IOException) {
            VoicePackOutcome.Failed(listOf(e.message ?: "${spec.id}: cannot install voice pack"))
        }
    }

    internal data class ExtractedArchive(
        val files: Map<String, VerifiedVoicePacks.ExtractedFile>,
        val dirs: Set<String>
    )

    internal data class UnwrappedPack(
        val packDir: File,
        val files: Map<String, VerifiedVoicePacks.ExtractedFile>,
        val dirs: Set<String>
    )

    private fun unwrapRoot(tempDir: File, archive: ExtractedArchive): UnwrappedPack {
        val hasTopLevelOnnx = archive.files.keys.any {
            '/' !in it && it.endsWith(".onnx", ignoreCase = true)
        }
        if (hasTopLevelOnnx) {
            return UnwrappedPack(tempDir, archive.files, archive.dirs)
        }
        val topSegments = (archive.files.keys.asSequence() + archive.dirs.asSequence())
            .map { it.substringBefore('/') }
            .toSet()
        if (topSegments.size == 1) {
            val wrapper = topSegments.single()
            val prefix = "$wrapper/"
            if (wrapper != VerifiedVoicePacks.ESPEAK_DATA_DIR &&
                archive.files.isNotEmpty() &&
                archive.files.keys.all { it.startsWith(prefix) } &&
                archive.dirs.all { it == wrapper || it.startsWith(prefix) }
            ) {
                val strippedFiles = linkedMapOf<String, VerifiedVoicePacks.ExtractedFile>()
                for ((rel, entry) in archive.files) {
                    val trimmed = rel.removePrefix(prefix)
                    strippedFiles[trimmed] = entry.copy(relPath = trimmed)
                }
                val strippedDirs = archive.dirs
                    .mapNotNull { dir ->
                        if (dir == wrapper) null else dir.removePrefix(prefix)
                    }
                    .toSet()
                return UnwrappedPack(File(tempDir, wrapper), strippedFiles, strippedDirs)
            }
        }
        return UnwrappedPack(tempDir, archive.files, archive.dirs)
    }

    private fun samePackFiles(
        installedDir: File,
        incoming: Map<String, VerifiedVoicePacks.ExtractedFile>
    ): Boolean {
        val installed = try {
            collectRegularFiles(installedDir)
        } catch (_: IOException) {
            return false
        } ?: return false
        if (installed.keys != incoming.keys) return false
        for ((rel, expected) in incoming) {
            val file = installed[rel] ?: return false
            if (file.length() != expected.sizeBytes) return false
            val hash = ReceivePipeline.sha256Hex(file) ?: return false
            if (!hash.equals(expected.sha256, ignoreCase = true)) return false
        }
        return true
    }

    /** Returns null when [dir] has symlinks, non-regular files, or empty subdirectories. */
    private fun collectRegularFiles(dir: File): Map<String, File>? {
        val parent = dir.parentFile ?: return null
        val root = File(parent.canonicalFile, dir.name)
        if (!root.isDirectory || root.canonicalFile != root) return null
        val pending = ArrayDeque<File>().apply { add(root) }
        val files = linkedMapOf<String, File>()
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            if (current.canonicalFile != current) return null
            if (current.isDirectory) {
                val kids = current.listFiles() ?: return null
                if (kids.isEmpty() && current != root) return null
                for (kid in kids) pending.add(kid)
            } else if (current.isFile) {
                files[current.relativeTo(root).invariantSeparatorsPath] = current
            } else {
                return null
            }
        }
        return files
    }

    /**
     * Validates and normalizes a zip entry name. Rejects blank names, NUL
     * bytes, backslashes, leading slashes, Windows drive prefixes, empty
     * segments, `.`, and `..`.
     */
    @Throws(IOException::class)
    internal fun normalizeZipPath(rawName: String, isDirectory: Boolean): String {
        if (rawName.isBlank()) {
            throw IOException("voice-pack.zip: bad-entry: blank zip entry name")
        }
        if ('\u0000' in rawName || '\\' in rawName) {
            throw IOException("voice-pack.zip: bad-entry: illegal character in path: $rawName")
        }
        if (rawName.startsWith("/") || (rawName.length >= 2 && rawName[1] == ':')) {
            throw IOException("voice-pack.zip: path-escape: absolute path not allowed: $rawName")
        }
        val trimmed = if (isDirectory && rawName.endsWith("/")) {
            rawName.dropLast(1)
        } else {
            rawName
        }
        if (trimmed.isEmpty() || trimmed.endsWith("/")) {
            throw IOException("voice-pack.zip: bad-entry: malformed zip path: $rawName")
        }
        val segments = trimmed.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw IOException("voice-pack.zip: path-escape: unsafe entry path: $rawName")
            }
        }
        return trimmed
    }

    /**
     * Unpacks [zipFile] into [destDir] while hashing every file entry in one
     * pass. Rejects entry counts over [maxEntries], unpacked totals over
     * [maxTotalBytes], traversal, duplicate paths (case-insensitive), and
     * file/directory path collisions.
     */
    @Throws(IOException::class)
    internal fun unzipGuarded(
        zipFile: File,
        destDir: File,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES
    ): ExtractedArchive = ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
        extractGuarded(zip, destDir, maxEntries, maxTotalBytes) {
            zip.nextEntry?.let { it.name to it.isDirectory }
        }
    }

    internal fun extractGuarded(
        input: java.io.InputStream,
        destDir: File,
        maxEntries: Int = MAX_ZIP_ENTRIES,
        maxTotalBytes: Long = MAX_TOTAL_BYTES,
        nextEntry: () -> Pair<String, Boolean>?
    ): ExtractedArchive {
        if (!destDir.mkdirs() && !destDir.isDirectory) {
            throw IOException("voice-pack.zip: storage-error: cannot create unpack directory")
        }
        val base = destDir.canonicalFile
        var entries = 0
        var total = 0L
        val files = linkedMapOf<String, VerifiedVoicePacks.ExtractedFile>()
        val explicitDirs = linkedSetOf<String>()
        val seenFilesLower = hashSetOf<String>()
        val seenDirsLower = hashSetOf<String>()
        val explicitDirsLower = hashSetOf<String>()

        try {
            while (true) {
                val (name, isDirectory) = nextEntry() ?: break
                entries++
                if (entries > maxEntries) {
                    throw IOException(
                        "voice-pack.zip: too-many-files: more than $maxEntries entries"
                    )
                }
                val normalized = normalizeZipPath(name, isDirectory)
                val lower = normalized.lowercase(Locale.US)
                val target = File(base, normalized).canonicalFile
                if (!target.path.startsWith(base.path + File.separatorChar)) {
                    throw IOException(
                        "voice-pack.zip: path-escape: entry escapes the voice pack: ${name}"
                    )
                }
                // Check ancestor prefixes for file/directory collisions.
                var slash = lower.indexOf('/')
                while (slash > 0) {
                    val parentLower = lower.substring(0, slash)
                    if (parentLower in seenFilesLower) {
                        throw IOException(
                            "voice-pack.zip: duplicate-path: path collides with file: $normalized"
                        )
                    }
                    seenDirsLower.add(parentLower)
                    slash = lower.indexOf('/', slash + 1)
                }
                if (isDirectory) {
                    if (input.read() != -1) throw IOException("voice-pack.zip: directory contains file data")
                    if (lower in seenFilesLower || !explicitDirsLower.add(lower)) {
                        throw IOException(
                            "voice-pack.zip: duplicate-path: duplicate entry in archive: $normalized"
                        )
                    }
                    seenDirsLower.add(lower)
                    explicitDirs.add(normalized)
                    target.mkdirs()
                } else {
                    if (lower in seenDirsLower || !seenFilesLower.add(lower)) {
                        throw IOException(
                            "voice-pack.zip: duplicate-path: duplicate entry in archive: $normalized"
                        )
                    }
                    target.parentFile?.mkdirs()
                    val digest = MessageDigest.getInstance("SHA-256")
                    var fileBytes = 0L
                    target.outputStream().buffered().use { out ->
                        val buf = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > maxTotalBytes) {
                                throw IOException(
                                    "voice-pack.zip: too-large: over $maxTotalBytes bytes unpacked"
                                )
                            }
                            digest.update(buf, 0, read)
                            out.write(buf, 0, read)
                            fileBytes += read
                        }
                    }
                    val sha = digest.digest().joinToString("") {
                        String.format(Locale.US, "%02x", it)
                    }
                    files[normalized] = VerifiedVoicePacks.ExtractedFile(
                        relPath = normalized,
                        sizeBytes = fileBytes,
                        sha256 = sha
                    )
                }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("voice-pack.zip: bad-zip: ${e.message ?: "cannot unpack"}", e)
        }
        if (entries == 0) throw IOException("voice-pack.zip: empty-zip: no entries")
        return ExtractedArchive(files = files, dirs = explicitDirs)
    }
}
