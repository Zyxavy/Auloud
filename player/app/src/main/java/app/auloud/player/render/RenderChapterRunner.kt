package app.auloud.player.render

import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.data.ProgressRepository
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.EngineRegistry
import app.auloud.player.tts.TtsVoiceStore
import java.io.File

/** Engine graph for one render run (registry plus globals, released on destroy or at the next build). */
internal data class RenderGraph(
    val registry: EngineRegistry,
    val globals: TtsVoiceStore
)

internal sealed interface ChapterStepV2 {
    data class Done(val job: RenderJob, val didRerenderGain: Boolean = false) : ChapterStepV2
    data object Stop : ChapterStepV2
}

/** The service state and job transitions the chapter pipeline reads and drives. */
internal interface RenderChapterHost {
    var bookGainsLinear: Map<String, Double>
    var chapterLabel: String
    var chapterSentences: Int
    var chapterSentenceDone: Int
    var planDone: Int
    val planTotal: Int
    val pauseRequested: Boolean
    val cancelRequested: Boolean
    fun refreshProgress()
    fun failJob(job: RenderJob, bundleDir: String, reason: String)
    fun cancelJob(job: RenderJob, bundleDir: String)
    fun pauseJob(job: RenderJob, bundleDir: String)
    fun persistJob(bundleDir: String, job: RenderJob)
}

/**
 * Per-chapter render pipeline of [RenderService]: guards, spool, assemble,
 * encode, finalize or swap, progress conversion. Moved out of the service
 * unchanged; the service state it touches goes through [host].
 */
internal class RenderChapterRunner(
    private val host: RenderChapterHost,
    private val reader: RenderBookReader,
    private val storage: BundleStorage,
    private val fileIo: RenderFileIo,
    private val spoolIo: SpoolIo,
    private val progressRepository: () -> ProgressRepository,
    private val versionOf: (String) -> String?,
    private val freeBytes: (bundleDir: String) -> Long,
    private val info: (String) -> Unit = {},
    private val warn: (String) -> Unit = {}
) {
    /**
     * VS3: renders one plan chapter with narrowed voices and swap-safe
     * finalize (D-114, D-116, D-117, D-120).
     *
     * Unrendered chapters take the first-render path (canonical audio,
     * narrowed fingerprint, first-wins gains, sid conversion). Rendered
     * chapters take the swap path (versioned audio, retimed JSON,
     * manifest switch, deferred old delete, merged gains, ms conversion
     * after a successful swap via [RerenderProgressAfterSwap]). Cancel or
     * failure skips the conversion entirely and leaves old audio plus
     * the old fingerprint untouched and the chapter stays Stale.
     *
     * VS6: re-render chapters re-check voices plus swap storage before
     * spooling (a byte of new audio): a missing engine, voice or model
     * pack fails the job with the missing piece plus the voice-screen
     * fix path, and low storage fails it with needed vs free numbers.
     * Both leave the old audio plus the manifest untouched.
     */
    suspend fun renderOneChapterV2(
        bookId: String,
        bundleDir: String,
        spoolDir: String,
        job: RenderJob,
        pos: Int,
        graph: RenderGraph,
        rerenderGainsDone: Boolean,
        rerenderGainDb: Map<String, Double>?
    ): ChapterStepV2 {
        val manifest = reader.readManifest(bundleDir) ?: run {
            host.failJob(job, bundleDir, "manifest unreadable")
            return ChapterStepV2.Stop
        }
        RerenderGuards.checkNotReadOnly(BookVoices.isReadOnly(manifest)).onFailure { e ->
            host.failJob(job, bundleDir, e.message ?: BookVoices.READ_ONLY_MESSAGE)
            return ChapterStepV2.Stop
        }
        val bookVoices = try {
            RerenderFirstRender.readBookVoices(manifest, graph.globals)
        } catch (e: Exception) {
            host.failJob(job, bundleDir, "book voices unreadable (${e.message})")
            return ChapterStepV2.Stop
        }
        val sorted = manifest.chapters.sortedBy { it.index }
        val entry = sorted.getOrNull(pos) ?: run {
            host.failJob(job, bundleDir, "plan chapter $pos is out of range")
            return ChapterStepV2.Stop
        }
        val number = entry.index
        val textRel = entry.text
        val isRerender = entry.durationMs != null && entry.audio.isNotBlank()
        if (isRerender) {
            val voiceCheck = RerenderGuards.checkVoicesAvailable(bookVoices, graph.registry)
            if (voiceCheck.isFailure) {
                val message = voiceCheck.exceptionOrNull()?.message
                    ?: "voice setup failed"
                host.failJob(job, bundleDir, "chapter $number: $message")
                return ChapterStepV2.Stop
            }
            val chapterAudioMs = entry.durationMs?.takeIf { it > 0 }
                ?: RenderEstimates.DEFAULT_CHAPTER_AUDIO_MS
            val free = try {
                freeBytes(bundleDir)
            } catch (_: Exception) {
                Long.MAX_VALUE
            }
            val storageCheck = RerenderGuards.checkSwapStorage(free, chapterAudioMs)
            if (storageCheck.isFailure) {
                val message = storageCheck.exceptionOrNull()?.message
                    ?: "Not enough storage for re-render swap"
                host.failJob(job, bundleDir, "chapter $number: $message")
                return ChapterStepV2.Stop
            }
        }
        val oldAudioRel = entry.audio.takeIf { it.isNotBlank() }
        val oldFingerprint = (entry.renderFingerprint as? kotlinx.serialization.json.JsonObject)
            ?.let { RenderFingerprint.fromJsonObject(it) }
        info("chapter start book=$bookId number=$number pos=$pos rerender=$isRerender")
        host.chapterLabel = "Chapter $number"
        host.chapterSentences = 0
        host.chapterSentenceDone = 0
        host.refreshProgress()
        val rawChapter = try {
            storage.readText(resolveInBook(bundleDir, textRel))
        } catch (e: Exception) {
            host.failJob(job, bundleDir, "chapter $number: cannot read text (${e.message})")
            return ChapterStepV2.Stop
        }
        val chapter = ChapterTextLoader.parse(textRel, rawChapter).getOrElse { e ->
            host.failJob(job, bundleDir, "chapter $number: text unreadable (${e.message})")
            return ChapterStepV2.Stop
        }
        if (isRerender && chapter.durationMs == null) {
            host.failJob(job, bundleDir, "chapter $number: manifest says rendered but text is untimed")
            return ChapterStepV2.Stop
        }
        host.chapterSentences = chapter.sentencesInOrder().size
        val usedRoles = try {
            RenderStaleness.rolesUsedInChapter(chapter)
        } catch (e: Exception) {
            host.failJob(job, bundleDir, "chapter $number: roles unreadable (${e.message})")
            return ChapterStepV2.Stop
        }
        val narrowed = RenderVoices.resolveForRoles(
            registry = graph.registry,
            store = BookVoiceStore(bookVoices),
            versionOf = versionOf,
            roles = usedRoles
        ).getOrElse { e ->
            host.failJob(job, bundleDir, "chapter $number: voice setup failed (${e.message})")
            return ChapterStepV2.Stop
        }
        val spooled = SpoolRenderer.renderChapterNarrowed(
            chapterPos = pos,
            chapterNumber = number,
            chapter = chapter,
            voices = narrowed,
            spoolDir = spoolDir,
            io = spoolIo,
            shouldCancel = { host.pauseRequested || host.cancelRequested },
            onReleasePass = { },
            onSentenceDone = {
                host.chapterSentenceDone++
                host.refreshProgress()
            }
        )
        when (spooled) {
            is ChapterSpoolOutcome.Failed -> {
                host.failJob(job, bundleDir, spooled.reason)
                return ChapterStepV2.Stop
            }
            is ChapterSpoolOutcome.Cancelled -> {
                if (host.cancelRequested) host.cancelJob(job, bundleDir) else host.pauseJob(job, bundleDir)
                return ChapterStepV2.Stop
            }
            is ChapterSpoolOutcome.Completed -> {
                val summary = spooled.summary
                info("chapter $number spooled=${summary.spooled} skipped=${summary.skipped} " +
                        "retried=${summary.retried.size} roles=${usedRoles.sorted()}"
                )
                if (!isRerender && host.bookGainsLinear.isEmpty()) {
                    try {
                        val peaks = LinkedHashMap<String, Float>()
                        if (usedRoles.contains("narrator")) peaks["narrator"] = summary.peakNarrator
                        if (usedRoles.contains("dialogue")) peaks["dialogue"] = summary.peakDialogue
                        if (peaks.isNotEmpty()) {
                            val derived = BookGains.derive(peaks)
                            host.bookGainsLinear = derived.linear
                            info("book gains derived: ${derived.db}")
                        }
                    } catch (e: Exception) {
                        warn("book gain derive failed: ${e.message}")
                    }
                }
                if (isRerender) {
                    return renderRerenderSwap(
                        bookId = bookId,
                        bundleDir = bundleDir,
                        spoolDir = spoolDir,
                        job = job,
                        pos = pos,
                        number = number,
                        oldChapter = chapter,
                        oldAudioRel = oldAudioRel ?: RenderFinalize.deviceAudioRel(number),
                        oldFingerprint = oldFingerprint,
                        usedRoles = usedRoles,
                        narrowed = narrowed,
                        summary = summary,
                        rerenderGainsDone = rerenderGainsDone,
                        rerenderGainDb = rerenderGainDb
                    )
                }
                val audioRel = RenderFinalize.deviceAudioRel(number)
                val encoded = assembleAndEncode(job, bundleDir, spoolDir, number, chapter, audioRel)
                    ?: return ChapterStepV2.Stop
                val gainDb = try {
                    val peaks = LinkedHashMap<String, Float>()
                    if (usedRoles.contains("narrator")) peaks["narrator"] = summary.peakNarrator
                    if (usedRoles.contains("dialogue")) peaks["dialogue"] = summary.peakDialogue
                    if (peaks.isEmpty()) emptyMap() else BookGains.derive(peaks).db
                } catch (_: Exception) {
                    emptyMap()
                }
                val finalized = RenderFinalize.finalizeChapter(
                    bundleDir = bundleDir,
                    chapterNumber = number,
                    audioRel = audioRel,
                    timings = encoded.first.timings,
                    durationMs = encoded.first.durationMs,
                    fingerprint = narrowed.fingerprint,
                    gainDb = gainDb,
                    encoderOffsetMs = 0,
                    io = fileIo
                ).getOrElse { e ->
                    host.failJob(job, bundleDir, "chapter $number: finalize failed (${e.message})")
                    return ChapterStepV2.Stop
                }
                convertProgress(bookId, bundleDir, pos, number)
                sweepChapterSpool(spoolDir, number)
                val advanced = try {
                    RenderJobs.onChapterDone(job, pos)
                } catch (e: Exception) {
                    host.failJob(job, bundleDir, "chapter $number: job advance failed (${e.message})")
                    return ChapterStepV2.Stop
                }
                host.persistJob(bundleDir, advanced)
                host.planDone = advanced.completedChapters.size
                info("chapter done book=$bookId number=$number " +
                        "duration=${finalized.durationMs}ms done=${host.planDone}/${host.planTotal}"
                )
                host.refreshProgress()
                return ChapterStepV2.Done(advanced, false)
            }
        }
    }
    /** VS3: swap-path finish for one already-rendered chapter (D-116, D-117, D-120). */
    // Position converts after a successful swap via RerenderProgressAfterSwap;
    // a swap failure returns before conversion so old audio keeps old position,
    // and a cancelled job stops before conversion via shouldConvertAfterSwap.
    suspend fun renderRerenderSwap(
        bookId: String,
        bundleDir: String,
        spoolDir: String,
        job: RenderJob,
        pos: Int,
        number: Int,
        oldChapter: app.auloud.player.bundle.ChapterText,
        oldAudioRel: String,
        oldFingerprint: RenderFingerprint?,
        usedRoles: Set<String>,
        narrowed: NarrowedResolvedVoices,
        summary: ChapterSpoolSummary,
        rerenderGainsDone: Boolean,
        rerenderGainDb: Map<String, Double>?
    ): ChapterStepV2 {
        val newAudioRel = try {
            RerenderSwap.versionedAudioRel(number, narrowed.fingerprint)
        } catch (e: Exception) {
            host.failJob(job, bundleDir, "chapter $number: versioned name failed (${e.message})")
            return ChapterStepV2.Stop
        }
        val encoded = assembleAndEncode(job, bundleDir, spoolDir, number, oldChapter, newAudioRel)
            ?: return ChapterStepV2.Stop
        var didGain = false
        val gainForManifest: Map<String, Double>? = if (rerenderGainsDone) {
            rerenderGainDb
        } else {
            try {
                val peaks = LinkedHashMap<String, Float>()
                if (usedRoles.contains("narrator")) peaks["narrator"] = summary.peakNarrator
                if (usedRoles.contains("dialogue")) peaks["dialogue"] = summary.peakDialogue
                val fresh = if (peaks.isEmpty()) emptyMap() else BookGains.derive(peaks).db
                val changed = RerenderGains.changedRoles(oldFingerprint, narrowed.fingerprint, usedRoles)
                val merged = RerenderGains.mergeGains(rerenderGainDb, fresh, changed)
                if (changed.isNotEmpty()) {
                    info("chapter $number gain re-derived for $changed: $merged")
                }
                didGain = changed.isNotEmpty()
                merged.takeIf { it.isNotEmpty() }
            } catch (e: Exception) {
                warn("chapter $number gain re-derive failed: ${e.message}")
                rerenderGainDb
            }
        }
        if (!rerenderGainsDone && gainForManifest != null) {
            try {
                val linear = LinkedHashMap<String, Double>()
                for ((role, db) in gainForManifest) {
                    linear[role] = AssemblyMath.gainForDb(db)
                }
                host.bookGainsLinear = linear
            } catch (e: Exception) {
                warn("chapter $number gain apply failed: ${e.message}")
            }
        }
        val swapped = RerenderSwap.finalizeRerender(
            bundleDir = bundleDir,
            chapterNumber = number,
            oldAudioRel = oldAudioRel,
            newAudioRel = newAudioRel,
            timings = encoded.first.timings,
            durationMs = encoded.first.durationMs,
            fingerprint = narrowed.fingerprint,
            gainDb = gainForManifest,
            encoderOffsetMs = 0,
            io = fileIo
        ).getOrElse { e ->
            host.failJob(job, bundleDir, "chapter $number: swap failed (${e.message})")
            return ChapterStepV2.Stop
        }
        if (!RerenderProgressAfterSwap.shouldConvertAfterSwap(
                swapSucceeded = true,
                cancelled = host.cancelRequested
            )
        ) {
            host.cancelJob(job, bundleDir)
            return ChapterStepV2.Stop
        }
        convertRerenderProgressAfterSwap(bookId, bundleDir, pos, number, oldChapter)
        if (swapped.deferredOldAudio != null) {
            info("chapter $number old audio deferred (open): ${swapped.deferredOldAudio}")
        }
        sweepChapterSpool(spoolDir, number)
        val advanced = try {
            RenderJobs.onChapterDone(job, pos)
        } catch (e: Exception) {
            host.failJob(job, bundleDir, "chapter $number: job advance failed (${e.message})")
            return ChapterStepV2.Stop
        }
        host.persistJob(bundleDir, advanced)
        host.planDone = advanced.completedChapters.size
        info("chapter re-rendered book=$bookId number=$number " +
                "duration=${swapped.durationMs}ms done=${host.planDone}/${host.planTotal}"
        )
        host.refreshProgress()
        return ChapterStepV2.Done(advanced, didGain)
    }

    private class AssemblyStopped : Exception()

    private fun assembleAndEncode(
        job: RenderJob,
        bundleDir: String,
        spoolDir: String,
        number: Int,
        chapter: app.auloud.player.bundle.ChapterText,
        audioRel: String
    ): Pair<AssembledChapterResult, EncodedChapter>? {
        val encoder = try {
            AndroidAudioEncoder(number, resolveInBook(bundleDir, audioRel))
        } catch (e: Exception) {
            host.failJob(job, bundleDir, "chapter $number: encoder failed (${e.message})")
            return null
        }
        val adapter = AudioEncoderSinkAdapter(encoder, number)
        return try {
            val indexRaw = spoolIo.readText(SpoolFiles.indexPath(spoolDir, number))
            val index = SpoolIndex.parse(indexRaw)
                ?: throw IllegalStateException("chapter $number: spool index unreadable")
            val assembled = ChapterAssembler.assembleFromSpool(
                chapterNumber = number,
                chapter = chapter,
                index = index,
                loadPcm = { entry ->
                    if (host.pauseRequested || host.cancelRequested) throw AssemblyStopped()
                    try {
                        File(SpoolFiles.path(spoolDir, entry.file)).readBytes()
                    } catch (e: Exception) {
                        throw IllegalArgumentException(
                            "chapter $number sentence ${entry.sid}: " +
                                "spool file ${entry.file} unreadable (${e.message})"
                        )
                    }
                },
                bookGainsLinear = host.bookGainsLinear,
                sink = adapter
            )
            val encoded = adapter.encoded
                ?: throw IllegalStateException("chapter $number: encoder produced no file")
            if (encoded.sampleCount != assembled.sampleCount ||
                encoded.durationMs != assembled.durationMs
            ) {
                throw IllegalStateException("chapter $number: encoder file disagrees with assembly")
            }
            assembled to encoded
        } catch (e: Exception) {
            try {
                encoder.abort()
            } catch (_: Exception) {
            }
            when {
                e !is AssemblyStopped -> host.failJob(
                    job, bundleDir, "chapter $number: assembly or encode failed (${e.message})"
                )
                host.cancelRequested -> host.cancelJob(job, bundleDir)
                else -> host.pauseJob(job, bundleDir)
            }
            null
        }
    }
    /** Best-effort sid-to-ms progress conversion after a chapter renders (RN7 hook). */
    suspend fun convertProgress(bookId: String, bundleDir: String, pos: Int, number: Int) {
        try {
            val saved = progressRepository().load(bookId).getOrNull() ?: return
            val timedRaw = fileIo.readText(resolveInBook(bundleDir, RenderFinalize.chapterTextRel(number)))
            val timed = ChapterTextLoader.parse(RenderFinalize.chapterTextRel(number), timedRaw)
                .getOrNull() ?: return
            val converted = RenderProgress.convertOnRender(saved, pos, timed)
            if (converted != null && converted != saved) {
                progressRepository().save(converted.bookId, converted.chapterIndex, converted.positionMs)
                info("progress converted book=$bookId chapter=$pos to ${converted.positionMs}ms")
            }
        } catch (e: Exception) {
            warn("progress conversion skipped: ${e.message}")
        }
    }
    /** VS3: best-effort ms conversion after a successful re-render swap (D-117). */
    suspend fun convertRerenderProgressAfterSwap(
        bookId: String,
        bundleDir: String,
        pos: Int,
        number: Int,
        oldChapter: app.auloud.player.bundle.ChapterText
    ) {
        try {
            val saved = progressRepository().load(bookId).getOrNull() ?: return
            val converted = RerenderProgressAfterSwap.convertAfterSwap(
                bundleDir, number, saved, pos, oldChapter, fileIo
            ) ?: return
            if (converted != saved) {
                progressRepository().save(
                    converted.bookId,
                    converted.chapterIndex,
                    converted.positionMs,
                    converted.sentenceSid
                )
                info("progress rerender converted book=$bookId chapter=$pos to ${converted.positionMs}ms")
            }
        } catch (e: Exception) {
            warn("progress rerender conversion skipped: ${e.message}")
        }
    }
    fun sweepChapterSpool(spoolDir: String, number: Int) {
        try {
            for (pcm in spoolIo.listFiles(spoolDir, SpoolFiles.chapterPrefix(number), ".pcm")) {
                spoolIo.deleteIfExists(pcm)
            }
            spoolIo.deleteIfExists(SpoolFiles.indexPath(spoolDir, number))
        } catch (e: Exception) {
            warn("spool sweep failed: ${e.message}")
        }
    }
}
