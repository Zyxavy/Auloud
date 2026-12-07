package app.auloud.player.render

import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.Manifest
import app.auloud.player.ingest.SPEAKER_DIALOGUE
import app.auloud.player.ingest.SPEAKER_NARRATOR
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.ReadGuardOutcome
import app.auloud.player.storage.STALL_TIMEOUT_MS
import app.auloud.player.storage.guardedRead
import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.TtsVoiceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * VS5: per-book staleness scan for badges, chips and banners (D-114, D-115).
 *
 * Classifies every manifest chapter through VS2 [RenderStaleness] so the
 * library chip, the hub chapter list and the complete-book chapter list
 * all read the same states. Wiring over existing logic; no new pipeline.
 *
 * Inputs: the already-parsed [Manifest] (the caller owns the manifest
 * read), one chapter text per RENDERED chapter through [readChapterText]
 * (unrendered chapters classify NOT_RENDERED with no read), the globals
 * for [BookVoices.read], and live engine versions for [versionOf].
 * Chapter texts stream one at a time: only role flags are kept, never the
 * text, so the one-chapter memory rule holds (same counting-pass shape as
 * the panel word-count load).
 *
 * Honesty rules (each covered by a JVM test):
 * - Read-only books (Scribe PC audio, legacy 1.x) return null: their
 *   chapters carry no device fingerprints, so every one would read STALE
 *   by the unknown-means-stale rule, and re-render is blocked for them
 *   anyway (VS6). No chip, no badges, no banner.
 * - Books with zero rendered chapters return null with NO chapter read:
 *   there is nothing stale, and the job-progress badges already say so.
 * - An unreadable or unparsable chapter text falls back to both roles
 *   (conservative: any voice change stales it, and a missing fingerprint
 *   already stales it as unknown). Unknown never reads CURRENT, so a
 *   failure can only prompt a re-render, never silently mismatch.
 *
 * Pure apart from the injected [readChapterText]; API 24 safe, no new
 * dependency, no permission. Callers catch around [scan] (fail-open:
 * null means "no stale UI", never a crash); the chapter loop itself
 * never throws for per-chapter problems.
 */
data class StaleBookData(
    /** 0-based manifest position to staleness (every chapter, incl. unrendered). */
    val states: Map<Int, ChapterStaleState>,
    val summary: BookStalenessSummary
)

object StaleBookScan {

    internal suspend fun scanStored(
        manifest: Manifest,
        storage: BundleStorage,
        bundleDir: String,
        globals: TtsVoiceStore,
        versionOf: (namespace: String) -> String?,
        timeoutMs: Long = STALL_TIMEOUT_MS,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): StaleBookData? {
        val root = bundleDir.trimEnd('/')
        val outcome = guardedRead(timeoutMs, dispatcher) {
            val scanContext = currentCoroutineContext()
            scan(manifest, { rel ->
                scanContext.ensureActive()
                storage.readText("$root/$rel")
            }, globals, versionOf)
        }
        return (outcome as? ReadGuardOutcome.Ok)?.value
    }

    /**
     * Scans one book. Returns null for read-only books and for books
     * with nothing rendered (see file KDoc); otherwise per-chapter
     * states plus the book summary.
     *
     * @param readChapterText raw chapter JSON for a manifest `text` rel,
     * or null when unreadable (the chapter reads stale-ward, never
     * current).
     */
    fun scan(
        manifest: Manifest,
        readChapterText: (textRel: String) -> String?,
        globals: TtsVoiceStore,
        versionOf: (namespace: String) -> String?
    ): StaleBookData? = scanRoles(manifest, globals, versionOf) { rel ->
        readChapterRoles(rel, readChapterText)
    }

    internal fun scanRoles(
        manifest: Manifest,
        globals: TtsVoiceStore,
        versionOf: (namespace: String) -> String?,
        readRoles: (textRel: String) -> Set<String>?
    ): StaleBookData? {
        if (BookVoices.isReadOnly(manifest)) return null
        val sorted = manifest.chapters.sortedBy { it.index }
        if (sorted.none { it.durationMs != null }) return null
        val bookVoices = BookVoices.read(manifest, globals)
        val states = LinkedHashMap<Int, ChapterStaleState>(sorted.size)
        val unknownRoles = setOf(SPEAKER_NARRATOR, SPEAKER_DIALOGUE)
        val versions = mutableMapOf<String, String?>()
        val scanVersionOf: (String) -> String? = { namespace ->
            if (namespace !in versions) versions[namespace] = versionOf(namespace)
            versions[namespace]
        }
        for ((pos, entry) in sorted.withIndex()) {
            if (entry.durationMs == null) {
                states[pos] = ChapterStaleState.NOT_RENDERED
                continue
            }
            states[pos] = RenderStaleness.classifyChapter(
                durationMs = entry.durationMs,
                storedJson = entry.renderFingerprint,
                bookVoices = bookVoices,
                versionOf = scanVersionOf,
                usedRoles = readRoles(entry.text) ?: unknownRoles
            )
        }
        val summary = RenderStaleness.summarizeClassified(sorted.asSequence().mapIndexed { pos, entry ->
            states.getValue(pos) to entry.durationMs
        })
        return StaleBookData(states = states, summary = summary)
    }

    /** A failed read or parse yields no reusable role data. */
    internal fun readChapterRoles(
        textRel: String,
        readChapterText: (textRel: String) -> String?
    ): Set<String>? = try {
        readChapterText(textRel)?.let { raw ->
            ChapterTextLoader.parse(textRel, raw).getOrNull()?.let(RenderStaleness::rolesUsedInChapter)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}
