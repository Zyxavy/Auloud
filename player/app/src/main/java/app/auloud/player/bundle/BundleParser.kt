package app.auloud.player.bundle

import app.auloud.player.storage.BundleStorage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * WP2: reads and parses `manifest.json` from a bundle directory.
 *
 * Returns `Result.success(Manifest)` on valid input, `Result.failure` with a
 * message naming `manifest.json` and the rule broken otherwise (missing file,
 * malformed JSON, missing required field).
 *
 * API 24 safe: uses `java.io.File` only.
 */
object BundleParser {

    internal val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Same 8 MB ceiling as chapter text ([BundleValidator.MAX_TEXT_BYTES]). */
    const val MAX_MANIFEST_BYTES = BundleValidator.MAX_TEXT_BYTES

    private fun <T> tooLarge(): Result<T> = Result.failure(
        IOException("manifest.json: too large: over $MAX_MANIFEST_BYTES bytes")
    )

    fun parse(bundleDir: File): Result<Manifest> {
        val manifestFile = File(bundleDir, "manifest.json")
        if (manifestFile.length() > MAX_MANIFEST_BYTES) return tooLarge()
        val text: String
        try {
            text = manifestFile.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            return Result.failure(
                IOException("manifest.json: cannot read ${manifestFile.path}: ${e.message}", e)
            )
        } catch (e: SecurityException) {
            return Result.failure(
                IOException("manifest.json: cannot read ${manifestFile.path}: ${e.message}", e)
            )
        }
        return parseText(text)
    }

    /**
     * Reads and parses the manifest at [path] through [storage], refusing an
     * oversize file by [BundleStorage.sizeBytes] before reading it into memory.
     */
    fun parseFrom(storage: BundleStorage, path: String): Result<Manifest> {
        val text = read(storage, path).getOrElse { return Result.failure(it) }
        return parseText(text)
    }

    internal fun read(storage: BundleStorage, path: String): Result<String> {
        val size = storage.sizeBytes(path)
        if (size != null && size > MAX_MANIFEST_BYTES) return tooLarge()
        val text = try {
            storage.readText(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(IOException("manifest.json: cannot read $path: ${e.message}", e))
        }
        return Result.success(text)
    }

    /** Parses an in-memory `manifest.json` payload (used by tests for the unknown-keys case). */
    fun parseText(text: String): Result<Manifest> {
        if (BundleValidator.utf8ByteLength(text) > MAX_MANIFEST_BYTES) return tooLarge()
        return try {
            Result.success(json.decodeFromString(Manifest.serializer(), text))
        } catch (e: SerializationException) {
            Result.failure(
                IllegalArgumentException("manifest.json: invalid or incomplete manifest: ${e.message}", e)
            )
        } catch (e: IllegalArgumentException) {
            Result.failure(
                IllegalArgumentException("manifest.json: invalid or incomplete manifest: ${e.message}", e)
            )
        }
    }
}
