package app.auloud.player.render

import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.Manifest
import app.auloud.player.storage.BundleStorage
import java.io.IOException

/** Manifest-derived rels (chapter text) must stay inside the book; callers wrap reads in try. */
internal fun resolveInBook(dir: String, rel: String): String =
    BundleValidator.safeJoin(dir, rel) ?: throw IOException("path escapes the book: $rel")

internal class RenderBookReader(
    private val storage: BundleStorage,
    private val warn: (String) -> Unit = {}
) {
    fun readManifest(bundleDir: String): Manifest? {
        return try {
            BundleParser.parseFrom(storage, resolveInBook(bundleDir, MANIFEST_FILE)).getOrNull()
        } catch (e: Exception) {
            warn("manifest read failed: ${e.message}")
            null
        }
    }

    fun chapterRoles(bundleDir: String, textRel: String): Set<String>? =
        StaleBookScan.readChapterRoles(textRel) { rel ->
            storage.readText(resolveInBook(bundleDir, rel))
        }

    /** Manifest `gain_db` back to linear gains (empty when absent; RN7 first-wins on write). */
    fun readManifestGains(bundleDir: String): Map<String, Double> {
        val manifest = readManifest(bundleDir) ?: return emptyMap()
        return RerenderGains.gainDbFromJson(manifest.gainDb)
            ?.mapValues { AssemblyMath.gainForDb(it.value) }
            ?: emptyMap()
    }

    /** VS3: manifest gain_db as a plain map (null when absent). */
    fun readManifestGainMap(bundleDir: String): Map<String, Double>? {
        return try {
            val manifest = readManifest(bundleDir) ?: return null
            RerenderGains.gainDbFromJson(manifest.gainDb)
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val MANIFEST_FILE = "manifest.json"
    }
}
