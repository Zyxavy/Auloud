package app.auloud.player.bundle

import app.auloud.player.storage.BundleStorage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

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
            val root = json.parseToJsonElement(text).jsonObject
            val source = root["source"] as? JsonObject
            if (source != null && "omitted" in source &&
                ("file" in source || source["omitted"] != JsonPrimitive(true) ||
                    root["spec_version"] != JsonPrimitive("1.3"))
            ) {
                return Result.failure(IllegalArgumentException("manifest.json: invalid source omission"))
            }
            if (root["spec_version"] == JsonPrimitive("1.3")) {
                val audio = root["audio"] as? JsonObject
                require(audio != null && "format" in audio) { "missing audio.format" }
                if (audio["format"] == JsonPrimitive("opus")) {
                    require(audio["channels"] == JsonPrimitive(1) && audio["cbr"] == JsonPrimitive(true) &&
                        audio["sample_rate"] == JsonPrimitive(48000) && audio["bitrate_kbps"] == JsonPrimitive(32)
                    ) { "expected mono 48000 Hz 32 kbps CBR Opus" }
                }
                require("render_state" !in root) { "render_state must be absent in 1.x bundles" }
            }
            Result.success(json.decodeFromJsonElement(Manifest.serializer(), root))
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
