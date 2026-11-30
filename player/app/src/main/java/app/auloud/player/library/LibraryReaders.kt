package app.auloud.player.library

import app.auloud.player.bundle.Manifest
import app.auloud.player.render.JavaFileRenderIo
import app.auloud.player.render.RenderFileIo
import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderStateStore
import app.auloud.player.render.StaleBookScan
import app.auloud.player.tts.TtsVoiceStore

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
fun readStaleCount(
    manifest: Manifest,
    bundleDir: String,
    readText: (path: String) -> String,
    globals: TtsVoiceStore,
    versionOf: (namespace: String) -> String?
): Int? {
    return try {
        val root = bundleDir.trimEnd('/')
        StaleBookScan.scan(
            manifest = manifest,
            readChapterText = { rel ->
                try {
                    readText("$root/$rel")
                } catch (_: Exception) {
                    null
                }
            },
            globals = globals,
            versionOf = versionOf
        )?.summary?.stale
    } catch (_: Exception) {
        null
    }
}
