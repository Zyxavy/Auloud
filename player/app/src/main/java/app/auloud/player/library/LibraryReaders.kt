package app.auloud.player.library

import app.auloud.player.bundle.Manifest
import app.auloud.player.render.JavaFileRenderIo
import app.auloud.player.render.RenderFileIo
import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderStateStore
import app.auloud.player.render.StaleBookScan
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.TtsVoiceStore
import kotlinx.coroutines.CancellationException

/**
 * RN9: render job progress for one bundle dir (library chips).
 * Best effort and never throwing (a throw reads as no job): SAF
 * tokens have no `java.io.File` meaning, so they read as no job.
 */
fun readRenderJobProgress(
    bundleDir: String,
    io: RenderFileIo = JavaFileRenderIo()
): RenderJobProgress? {
    return try {
        val job = RenderStateStore.load(bundleDir, io).getOrNull()
            ?: return null
        val total = job.plan.orderedChapters.size
        if (total <= 0) return null
        RenderJobProgress(
            done = job.completedChapters.size,
            total = total,
            state = job.state
        )
    } catch (_: Exception) {
        null
    }
}

/**
 * VS5: stale chapter count for one imported book (library chips).
 * Best effort and never throwing (null reads as no chip):
 * read-only books and books with nothing rendered scan as null, and
 * rendered chapter texts stream one at a time through [readText]
 * (the routing storage: file and picked-folder books alike).
 */
internal class LibraryStaleReader(
    private val storage: BundleStorage,
    private val globals: TtsVoiceStore,
    private val versionOf: (namespace: String) -> String?
) {
    private data class FileStamp(val modified: Long, val bytes: Long)
    private data class CachedRoles(val stamp: FileStamp, val roles: Set<String>)

    // Owned by one LibraryViewModel. Its scan mutex serializes access.
    private val cache = object : LinkedHashMap<String, CachedRoles>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRoles>): Boolean =
            size > 8_192
    }

    fun count(manifest: Manifest, bundleDir: String): Int? = try {
        val root = bundleDir.trimEnd('/')
        StaleBookScan.scanRoles(manifest, globals, versionOf) { rel ->
            val path = "$root/$rel"
            val stamp = stamp(path)
            val cached = cache[path]
            if (stamp != null && cached?.stamp == stamp) {
                cached.roles
            } else {
                cache.remove(path)
                val roles = StaleBookScan.readChapterRoles(rel) { storage.readText(path) }
                if (roles != null && stamp != null && stamp(path) == stamp) {
                    cache[path] = CachedRoles(stamp, roles)
                }
                roles
            }
        }?.summary?.stale
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun stamp(path: String): FileStamp? {
        val modified = storage.lastModified(path) ?: return null
        val bytes = storage.sizeBytes(path) ?: return null
        return FileStamp(modified, bytes)
    }
}
