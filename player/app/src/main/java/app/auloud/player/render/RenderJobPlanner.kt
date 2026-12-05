package app.auloud.player.render

import app.auloud.player.playback.PlaybackQueue
import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.EngineRegistry
import app.auloud.player.tts.TtsVoiceStore

/** Where planning reports user-facing outcomes (the service's notification channel). */
internal interface RenderJobNotifier {
    fun done(title: String, text: String)
    fun error(title: String, text: String)
}

/**
 * Job planning half of [RenderService]: resume a persisted job or plan a
 * fresh first-render or re-render job. Every dependency is a constructor
 * param so the logic runs on the JVM: [reader] for manifest reads,
 * [fileIo] for the persisted job, [versionOf] for engine versions,
 * [globals] for the global voice store, [freeBytes] for the swap storage
 * guard, [persist] to save a job, [onJob] to publish the job that will run
 * (the service keeps it as its current job).
 */
internal class RenderJobPlanner(
    private val reader: RenderBookReader,
    private val fileIo: RenderFileIo,
    private val versionOf: (String) -> String?,
    private val notifier: RenderJobNotifier,
    private val globals: () -> TtsVoiceStore,
    private val freeBytes: (bundleDir: String) -> Long,
    private val persist: (bundleDir: String, job: RenderJob) -> Unit,
    private val onJob: (RenderJob) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val info: (String) -> Unit = {},
    private val warn: (String) -> Unit = {}
) {
    /** Resumes a stored job of this book (state moves per the RN3 matrix); null when nothing is left to run. */
    private fun resumeStored(stored: RenderJob, bookId: String, bundleDir: String): RenderJob? {
        val resumed: RenderJob = when (stored.state) {
            RenderJobState.RUNNING,
            RenderJobState.PAUSED,
            RenderJobState.INTERRUPTED,
            RenderJobState.QUEUED -> try {
                RenderJobs.transition(
                    stored,
                    RenderJobState.RUNNING,
                    clock = clock
                )
            } catch (e: Exception) {
                warn("resume failed: ${e.message}")
                return null
            }
            RenderJobState.FAILED,
            RenderJobState.CANCELLED -> try {
                val queued = RenderJobs.transition(
                    stored,
                    RenderJobState.QUEUED,
                    clock = clock
                )
                RenderJobs.transition(
                    queued,
                    RenderJobState.RUNNING,
                    clock = clock
                )
            } catch (e: Exception) {
                warn("retry failed: ${e.message}")
                return null
            }
            RenderJobState.DONE -> {
                info("job already done book=$bookId")
                notifier.done("Audio ready", "All planned chapters have audio")
                return null
            }
        }
        if (RenderJobs.firstPending(resumed) == null) {
            val done = try {
                RenderJobs.transition(
                    resumed,
                    RenderJobState.DONE,
                    clock = clock
                )
            } catch (_: Exception) {
                resumed
            }
            persist(bundleDir, done)
            onJob(done)
            notifier.done("Audio ready", "All planned chapters have audio")
            return null
        }
        persist(bundleDir, resumed)
        onJob(resumed)
        info("job resumed book=$bookId state=${resumed.state} pending=${RenderJobs.firstPending(resumed)}")
        return resumed
    }

    /** Loads the persisted job or plans a fresh one; null when there is nothing to run. */
    suspend fun loadOrPlanJob(
        bookId: String,
        bundleDir: String,
        readingChapter: Int,
        scopeName: String,
        nextN: Int
    ): RenderJob? {
        val stored = RenderStateStore.load(bundleDir, fileIo).getOrElse { e ->
            warn("job load failed: ${e.message}")
            null
        }
        if (stored != null && stored.bookId == bookId) return resumeStored(stored, bookId, bundleDir)
        val manifest = reader.readManifest(bundleDir) ?: run {
            notifier.error("Making audio failed", "Manifest unreadable")
            return null
        }
        val sorted = manifest.chapters.sortedBy { it.index }
        val scope = when (scopeName) {
            RenderService.SCOPE_FROM_HERE -> RenderScope.FromHere
            RenderService.SCOPE_NEXT_N -> RenderScope.NextN(nextN.coerceAtLeast(1))
            else -> RenderScope.WholeBook
        }
        val plan = RenderPlanner.plan(
            bookId = bookId,
            chapterCount = sorted.size,
            readingChapter = readingChapter,
            scope = scope,
            isRendered = { pos -> sorted.getOrNull(pos)?.let(PlaybackQueue::isRenderedChapter) == true }
        )
        if (plan.orderedChapters.isEmpty()) {
            info("plan empty book=$bookId (nothing unrendered)")
            notifier.done("Nothing needs new audio", "Every planned chapter already has audio")
            return null
        }
        val now = clock()
        val fresh = RenderJob(
            bookId = bookId,
            state = RenderJobState.QUEUED,
            plan = plan,
            createdAt = now,
            updatedAt = now
        )
        val running = try {
            RenderJobs.transition(fresh, RenderJobState.RUNNING, clock = { now })
        } catch (e: Exception) {
            warn("job start failed: ${e.message}")
            return null
        }
        persist(bundleDir, running)
        onJob(running)
        info("job planned book=$bookId chapters=${plan.orderedChapters}")
        return running
    }

    /**
     * VS3: loads the persisted job or plans a fresh re-render.
     *
     * Stored jobs resume unchanged (first-render and re-render jobs share
     * the same file shape and queue rules). Fresh re-render jobs select
     * via [RerenderPlanner] from VS2 staleness (OUTDATED never auto,
     * NOT_RENDERED stays on the first-render path). Null when there is
     * nothing stale to do.
     *
     * VS6: fresh plans are guarded before any job is created
     * ([RerenderGuards]): read-only books refuse with the plain model
     * message, missing engine or voice refuses naming the missing piece
     * plus the voice-screen fix path (only when [registry] is supplied),
     * and low swap storage refuses with needed vs free numbers. Every
     * refusal notifies and creates no job, leaving audio plus manifest
     * untouched. Playback never consults these guards (it keys on audio
     * presence only), so existing audio keeps playing while planning
     * refuses. The voice block is conservative: it refuses the whole job
     * even when only an unused role is missing (D-125).
     */
    suspend fun loadOrPlanRerenderJob(
        bookId: String,
        bundleDir: String,
        readingChapter: Int,
        modeName: String,
        registry: EngineRegistry? = null
    ): RenderJob? {
        val stored = RenderStateStore.load(bundleDir, fileIo).getOrElse { e ->
            warn("job load failed: ${e.message}")
            null
        }
        if (stored != null && stored.bookId == bookId) return resumeStored(stored, bookId, bundleDir)
        val manifest = reader.readManifest(bundleDir) ?: run {
            notifier.error("Making audio failed", "Manifest unreadable")
            return null
        }
        RerenderGuards.checkNotReadOnly(BookVoices.isReadOnly(manifest)).onFailure { e ->
            notifier.error("Can't make audio right now", e.message ?: BookVoices.READ_ONLY_MESSAGE)
            return null
        }
        val globals = try {
            globals()
        } catch (e: Exception) {
            warn("global voices unreadable: ${e.message}")
            return null
        }
        val bookVoices = try {
            RerenderFirstRender.readBookVoices(manifest, globals)
        } catch (e: Exception) {
            warn("book voices unreadable: ${e.message}")
            return null
        }
        if (registry != null) {
            val voiceCheck = RerenderGuards.checkVoicesAvailable(bookVoices, registry)
            if (voiceCheck.isFailure) {
                val message = voiceCheck.exceptionOrNull()?.message
                    ?: "voice setup failed"
                warn("rerender voices unavailable: $message")
                notifier.error("Can't make new audio right now", message)
                return null
            }
        }
        val sorted = manifest.chapters.sortedBy { it.index }
        val hasDialogue = reader.dialogueFlags(bundleDir, sorted)
        val mode = when (modeName) {
            RenderService.RERENDER_FROM_HERE -> RerenderMode.FROM_HERE
            RenderService.RERENDER_ALL -> RerenderMode.ALL
            else -> RerenderMode.STALE_ONLY
        }
        val plan = RerenderPlanner.plan(
            bookId = bookId,
            chapterCount = sorted.size,
            readingChapter = readingChapter,
            mode = mode,
            staleState = { pos ->
                val entry = sorted.getOrNull(pos) ?: return@plan ChapterStaleState.NOT_RENDERED
                RenderStaleness.classifyChapter(
                    entry = entry,
                    bookVoices = bookVoices,
                    versionOf = versionOf,
                    hasDialogue = hasDialogue[pos] == true
                )
            }
        )
        if (plan.orderedChapters.isEmpty()) {
            info("rerender plan empty book=$bookId mode=$modeName (nothing stale)")
            notifier.done("Nothing needs new audio", "Every chapter already matches the voices")
            return null
        }
        var staleAudioMs = 0L
        for (pos in plan.orderedChapters) {
            val entry = sorted.getOrNull(pos) ?: continue
            val known = entry.durationMs
            staleAudioMs += if (known != null && known > 0) {
                known
            } else {
                RenderEstimates.DEFAULT_CHAPTER_AUDIO_MS
            }
        }
        if (staleAudioMs > 0) {
            val free = try {
                freeBytes(bundleDir)
            } catch (_: Exception) {
                Long.MAX_VALUE
            }
            val storageCheck = RerenderGuards.checkSwapStorage(free, staleAudioMs)
            if (storageCheck.isFailure) {
                val message = storageCheck.exceptionOrNull()?.message
                    ?: "Not enough storage to make new audio"
                warn("rerender storage refused: $message")
                notifier.error("Can't make new audio right now", message)
                return null
            }
        }
        val now = clock()
        val fresh = RenderJob(
            bookId = bookId,
            state = RenderJobState.QUEUED,
            plan = plan,
            createdAt = now,
            updatedAt = now
        )
        val running = try {
            RenderJobs.transition(fresh, RenderJobState.RUNNING, clock = { now })
        } catch (e: Exception) {
            warn("rerender job start failed: ${e.message}")
            return null
        }
        persist(bundleDir, running)
        onJob(running)
        info("rerender job planned book=$bookId mode=$modeName chapters=${plan.orderedChapters}")
        return running
    }

    /** VS3: best-effort rerender selection under [voices] (planning-time chapter reads). */
    fun computeRerenderSelection(
        bundleDir: String,
        voices: BookVoices,
        readingChapter: Int = 0
    ): List<Int> {
        val manifest = reader.readManifest(bundleDir)
            ?: throw IllegalStateException("manifest unreadable")
        val sorted = manifest.chapters.sortedBy { it.index }
        val hasDialogue = reader.dialogueFlags(bundleDir, sorted)
        val savedPos = readingChapter
        return RerenderPlanner.select(
            chapterCount = sorted.size,
            readingChapter = savedPos,
            mode = RerenderMode.STALE_ONLY,
            staleState = { pos ->
                val entry = sorted.getOrNull(pos) ?: return@select ChapterStaleState.NOT_RENDERED
                RenderStaleness.classifyChapter(
                    entry = entry,
                    bookVoices = voices,
                    versionOf = versionOf,
                    hasDialogue = hasDialogue[pos] == true
                )
            }
        )
    }
}
