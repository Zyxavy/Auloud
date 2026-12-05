package app.auloud.player.render

import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.ProgressRepository
import app.auloud.player.playback.PlaybackQueue
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.ReadGuardOutcome
import app.auloud.player.storage.STALL_TIMEOUT_MS
import app.auloud.player.storage.SafPaths
import app.auloud.player.storage.guardedRead
import app.auloud.player.storage.secondsText
import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.EngineRegistry
import app.auloud.player.tts.TtsRole
import app.auloud.player.tts.TtsVoiceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * RN9: render panel state for one book (Slice 10).
 *
 * Plain class like [UnrenderedReaderViewModel]: owns its coroutines (a
 * [SupervisorJob] over [dispatcher]); call [clear] when the screen is
 * disposed. Everything Android (service intents, prefs writes, rescan)
 * arrives as callbacks, so the option mapping, estimate ranges, error
 * mapping and delete flow are plain-JVM-testable with fakes.
 *
 * Loading reads the manifest first and paints from it (rendered
 * chapters carry manifest durations; unrendered chapters start unknown
 * and the estimate says rough). A words pass then fills unrendered
 * chapters one at a time with cooperative cancellation: opening an
 * 1800-chapter book no longer reads every chapter JSON before anything
 * shows. Measured manifest durations always win; word counts size the
 * rest at [EST_MS_PER_WORD]; unreadable chapters fall back to the
 * [RenderEstimates] default and are counted as unknown (the panel says
 * the estimate is rough).
 *
 * VS5: the same load classifies every chapter through [StaleBookScan]
 * (one rendered-chapter JSON at a time, flags only) into [staleStates]
 * plus [staleSummary] for the chapter-list badges, the mixed-voice
 * banner and the stale actions. [versionOf] supplies live engine
 * versions (defaults to unknown, so expectations never build); re-render
 * starts ride [onStartRerender] as STALE_ONLY (see `StaleBadges` for why
 * there is no single-chapter mode).
 *
 * VS6: re-render starts are guarded before the service intent
 * ([RerenderGuards]): read-only books refuse with the plain model
 * message, missing engine or voice refuses naming the missing piece
 * plus the voice-screen fix path (only when [registry] is supplied),
 * and low storage refuses with needed vs free numbers (via [freeBytes];
 * defaults to unbounded so old callers keep the VS5 behavior). Every
 * refusal sets [RenderPanelState.error] and starts no job, leaving
 * audio plus manifest untouched.
 */
class RenderPanelViewModel(
    private val bookId: String,
    private val bundleDir: String,
    private val storage: BundleStorage,
    private val progress: ProgressRepository,
    private val voices: TtsVoiceStore,
    private val fileIo: RenderFileIo,
    private val onStartRender: (readingChapter: Int, scope: String, nextN: Int) -> Unit =
        { _, _, _ -> },
    private val onPauseRender: () -> Unit = {},
    private val onResumeRender: () -> Unit = {},
    private val onCancelRender: () -> Unit = {},
    private val onBookChanged: () -> Unit = {},
    private val versionOf: (namespace: String) -> String? = { null },
    private val onStartRerender: (readingChapter: Int, mode: RerenderMode) -> Unit =
        { _, _ -> },
    private val registry: EngineRegistry? = null,
    private val freeBytes: () -> Long = { Long.MAX_VALUE },
    /** OPEN3/OPEN5: stall budget for the whole panel load (tests shorten it). */
    private val stallTimeoutMs: Long = STALL_TIMEOUT_MS,
    /** OPEN3/OPEN5: where the guarded load runs (tests pin it). */
    private val readDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** How often a pending start looks for the job file (tests shorten it). */
    private val startPollMs: Long = 1_000L,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
) {

    private val _state = kotlinx.coroutines.flow.MutableStateFlow(
        RenderPanelState()
    )
    val state: kotlinx.coroutines.flow.StateFlow<RenderPanelState> = _state

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var audioMsByChapter = HashMap<Int, Long?>()
    /** Manifest identity behind the cached word counts (cleared on change). */
    private var cachedManifestId: String? = null
    /** Words-pass job (cancelled on reload; the scope owns the rest). */
    private var fillJob: Job? = null
    private var noSleep: (Long) -> Unit = {}
    /** VS5: error a bulk delete carries across the reload (reload freshens states first). */
    private var carriedError: String? = null
    /** OPEN5: stage the guarded load last reached; named when it stalls. */
    @Volatile
    private var loadStage: String = STAGE_MANIFEST
    /** The manifest the load reads first (stage text and errors name it). */
    private val manifestPath: String get() = join(bundleDir, MANIFEST_FILE)

    init {
        reload()
    }

    /** Cancels loads (screen disposed). */
    fun clear() {
        scope.cancel()
    }

    /** Re-reads the manifest, word counts and job file (after renders and deletes). */
    fun refresh() {
        reload()
    }

    /**
     * Starts the word-count fill when the estimate needs it (the hub
     * calls this when the render panel shows; never at book open, so
     * reading stays contention-free). No-op while a fill runs or when
     * every unrendered chapter already has audioMs.
     */
    fun ensureWordCounts() {
        if (fillJob?.isActive == true) return
        fillJob = scope.launch { fillWordCounts() }
    }

    /** Panel option (whole book, next N, from here); the estimate recomputes. */
    fun selectOption(option: RenderOption) {
        val current = _state.value
        if (current.option == option) return
        _state.value = current.copy(option = option, error = null)
        recomputeEstimate()
    }

    /** Next-N window size, clamped to 1..chapterCount. */
    fun setNextN(nextN: Int) {
        val current = _state.value
        val clamped = nextN.coerceIn(1, current.chapterCount.coerceAtLeast(1))
        if (current.nextN == clamped) return
        _state.value = current.copy(nextN = clamped, error = null)
        recomputeEstimate()
    }

    /**
     * Starts the render with the current option.
     *
     * An empty plan is a plain-language error, never a service start.
     * The start itself goes through [onStartRender] (the host sends the
     * [RenderService] intent); the service owns planning from there, so
     * this plan is only the estimate the panel shows.
     */
    fun start() {
        val current = _state.value
        if (current.isLoading || current.manifestError != null) return
        // A second tap while a job is queued, running or still starting is a no-op.
        if (current.startRequested || current.jobState in ACTIVE_JOB_STATES) return
        val plan = currentPlan()
        if (plan.orderedChapters.isEmpty()) {
            _state.value = current.copy(
                error = renderErrorText(
                    "Nothing to render: every planned chapter already has audio"
                )
            )
            return
        }
        _state.value = current.copy(error = null, startRequested = true)
        val before = loadJob()?.updatedAt
        onStartRender(current.readingChapter, scopeName(current.option), current.nextN)
        reloadJobOnly()
        watchStart(before)
    }

    /** The job file appears only after the service plans (can take minutes): poll until it does. */
    private fun watchStart(oldUpdatedAt: Long?) {
        scope.launch {
            repeat(START_WATCH_POLLS) {
                delay(startPollMs)
                val job = loadJob()
                // A job that already failed or was cancelled this start ends the wait too
                // (an older failed job file, unchanged, does not).
                val ended = job != null && job.updatedAt != oldUpdatedAt &&
                    (job.state == RenderJobState.FAILED || job.state == RenderJobState.CANCELLED)
                if (job?.state in ACTIVE_JOB_STATES || ended) {
                    reloadJobOnly()
                    _state.value = _state.value.copy(startRequested = false)
                    return@launch
                }
            }
            _state.value = _state.value.copy(startRequested = false)
        }
    }

    /** Per-chapter render action: this chapter plus nothing else. */
    fun renderChapter(chapterPos: Int) {
        val current = _state.value
        if (current.isLoading || current.manifestError != null) return
        if (chapterPos !in 0 until current.chapterCount) return
        _state.value = current.copy(error = null)
        onStartRender(chapterPos, RenderService.SCOPE_NEXT_N, 1)
        reloadJobOnly()
    }

    /**
     * VS5: re-renders the stale set (STALE_ONLY from the reading
     * position). The tapped chapter list passes the reading position;
     * the selection wraps, so every stale chapter renders. An empty
     * stale set is a plain-language error, never a service start.
     *
     * VS6: guarded before the intent (read-only, then empty, then
     * voices, then storage). Every refusal sets the error line and
     * starts nothing.
     */
    fun rerenderStale() {
        val current = _state.value
        if (current.isLoading || current.manifestError != null) return
        RerenderGuards.checkNotReadOnly(current.staleReadOnly).onFailure { e ->
            _state.value = current.copy(error = e.message)
            return
        }
        val stale = current.staleSummary?.stale ?: 0
        if (stale <= 0) {
            _state.value = current.copy(
                error = "Every rendered chapter already matches the voices."
            )
            return
        }
        val refused = guardRerender()
        if (refused != null) {
            _state.value = current.copy(error = refused)
            return
        }
        _state.value = current.copy(error = null)
        onStartRerender(current.readingChapter, RerenderMode.STALE_ONLY)
        reloadJobOnly()
    }

    /**
     * VS5: per-chapter re-render action: STALE_ONLY starting at
     * [chapterPos], so the tapped chapter renders first and the rest of
     * the stale set follows (there is no single-chapter pipeline mode;
     * see `StaleBadges`). The row shows this only for STALE chapters.
     *
     * VS6: same guards as the bulk button (read-only, then empty, then
     * voices, then storage). Every refusal sets the error line and
     * starts nothing.
     */
    fun rerenderChapterStale(chapterPos: Int) {
        val current = _state.value
        if (current.isLoading || current.manifestError != null) return
        if (chapterPos !in 0 until current.chapterCount) return
        RerenderGuards.checkNotReadOnly(current.staleReadOnly).onFailure { e ->
            _state.value = current.copy(error = e.message)
            return
        }
        val stale = current.staleSummary?.stale ?: 0
        if (stale <= 0) {
            _state.value = current.copy(
                error = "Every rendered chapter already matches the voices."
            )
            return
        }
        val refused = guardRerender()
        if (refused != null) {
            _state.value = current.copy(error = refused)
            return
        }
        _state.value = current.copy(error = null)
        onStartRerender(chapterPos, RerenderMode.STALE_ONLY)
        reloadJobOnly()
    }

    /**
     * VS6: voice plus storage guards shared by both re-render starts.
     *
     * Returns the refusal message, or null when clear. Read-only and
     * empty-set checks stay in the callers (they need the stale count
     * first); this covers the live-registry voice check (skipped when
     * no registry was supplied) plus the swap storage pre-check over
     * the stale summary audio (skipped when nothing stale). Pure reads:
     * no writes, no job, no audio or manifest touch on any path.
     */
    private fun guardRerender(): String? {
        val current = _state.value
        val manifest = current.manifest
        val reg = registry
        if (manifest != null && reg != null) {
            val bookVoices = try {
                BookVoices.read(manifest, voices)
            } catch (_: Exception) {
                null
            }
            if (bookVoices != null) {
                val voiceCheck = RerenderGuards.checkVoicesAvailable(bookVoices, reg)
                if (voiceCheck.isFailure) {
                    return voiceCheck.exceptionOrNull()?.message
                        ?: "voice setup failed"
                }
            }
        }
        val staleAudioMs = current.staleSummary?.staleAudioMs ?: 0L
        if (staleAudioMs > 0) {
            val free = try {
                freeBytes()
            } catch (_: Exception) {
                Long.MAX_VALUE
            }
            val storageCheck = RerenderGuards.checkSwapStorage(free, staleAudioMs)
            if (storageCheck.isFailure) {
                return storageCheck.exceptionOrNull()?.message
                    ?: "Not enough storage for re-render swap"
            }
        }
        return null
    }

    /**
     * VS5: deletes the audio of every STALE chapter (bulk "delete stale
     * audio"). Semantic (D-124): stale audio is the current playable
     * audio, so this removes playable audio and each chapter returns to
     * NOT_RENDERED (the existing per-chapter delete path); the normal
     * first-render path recreates them with the current voices. Current
     * chapters are untouched. Partial failures still reload (states show
     * the truth) and report the first failure naming file plus rule.
     */
    fun deleteStaleAudio() {
        val current = _state.value
        val stale = current.staleSummary?.stale ?: return
        if (stale <= 0) return
        val numbers = current.staleStates.entries
            .filter { it.value == ChapterStaleState.STALE }
            .mapNotNull { current.sortedNumbers.getOrNull(it.key) }
            .sorted()
        var firstFailure: Throwable? = null
        for (number in numbers) {
            RenderAudioDelete.deleteChapterAudio(bundleDir, number, fileIo, noSleep)
                .onFailure { e -> if (firstFailure == null) firstFailure = e }
        }
        carriedError = firstFailure?.let { renderErrorText(it.message) }
        onBookChanged()
        reload()
    }

    fun pause() {
        onPauseRender()
        reloadJobOnly()
    }

    fun resume() {
        onResumeRender()
        reloadJobOnly()
    }

    fun cancel() {
        onCancelRender()
        reloadJobOnly()
    }

    /** Deletes one rendered chapter's audio, then reloads and rescans. */
    fun deleteChapterByPos(chapterPos: Int) {
        val current = _state.value
        val number = current.sortedNumbers.getOrNull(chapterPos) ?: return
        val outcome = RenderAudioDelete.deleteChapterAudio(bundleDir, number, fileIo, noSleep)
        outcome.fold(
            onSuccess = {
                onBookChanged()
                reload()
            },
            onFailure = { e ->
                _state.value = _state.value.copy(error = renderErrorText(e.message))
            }
        )
    }

    /** Deletes the whole book's rendered audio, then reloads and rescans. */
    fun deleteAllAudio() {
        val outcome = RenderAudioDelete.deleteBookAudio(bundleDir, fileIo, noSleep)
        outcome.fold(
            onSuccess = {
                onBookChanged()
                reload()
            },
            onFailure = { e ->
                _state.value = _state.value.copy(error = renderErrorText(e.message))
            }
        )
    }

    /** Dismisses the error line (tap or retry). */
    fun dismissError() {
        _state.value = _state.value.copy(error = null)
    }

    private fun reload() {
        fillJob?.cancel()
        val kept = _state.value
        _state.value = kept.copy(isLoading = true)
        scope.launch {
            // OPEN1/OPEN5: the whole load runs under the stall guard, so a
            // rogue throw or a blocked read anywhere inside it (manifest,
            // reading position, job file) surfaces as a named panel error
            // instead of killing the loader silently (OPEN1: eternal
            // spinner; OPEN5: `Preparing…` forever when the wedge was past
            // the manifest). Cancellation still propagates so screen
            // dispose stays clean.
            val loaded = when (val outcome = guardedRead(stallTimeoutMs, readDispatcher) { loadBlocking() }) {
                is ReadGuardOutcome.Ok -> outcome.value
                is ReadGuardOutcome.Failed -> RenderPanelState(
                    isLoading = false,
                    manifestError = renderErrorText(loadFailureText(outcome))
                )
            }
            _state.value = loaded.copy(
                option = _state.value.option,
                nextN = _state.value.nextN,
                // VS5: a bulk delete carries its error across the reload.
                error = carriedError
            )
            carriedError = null
            recomputeEstimate()
        }
    }

    private fun reloadJobOnly() {
        scope.launch {
            val job = loadJob()
            val current = _state.value
            val renderedSet = current.renderedPositions.toSet()
            _state.value = current.copy(
                jobState = job?.state,
                jobDone = job?.completedChapters?.size ?: 0,
                jobTotal = job?.plan?.orderedChapters?.size ?: 0,
                jobError = job?.error,
                jobCurrentNumber = job?.currentChapter?.let { current.sortedNumbers.getOrNull(it) },
                chapterStates = current.sortedNumbers.indices.associateWith { pos ->
                    chapterStateFor(pos, pos in renderedSet, job)
                }
            )
        }
    }

    /**
     * OPEN3/OPEN5: plain-words text for a load that stalled or threw,
     * naming the stage it reached (the manifest keeps its own wording).
     */
    private fun loadFailureText(failed: ReadGuardOutcome.Failed): String {
        val name = failed.cause?.javaClass?.simpleName ?: "unknown error"
        return when {
            failed.stalled && loadStage == STAGE_MANIFEST ->
                "manifest unreadable: no answer within ${secondsText(stallTimeoutMs)} ($manifestPath), " +
                    "the storage read looks stuck"
            failed.stalled ->
                "panel load stuck while reading $loadStage: no answer within " +
                    "${secondsText(stallTimeoutMs)}, the storage read looks stuck"
            loadStage == STAGE_MANIFEST -> "manifest unreadable ($name: ${failed.cause?.message})"
            else -> "panel load failed while reading $loadStage ($name: ${failed.cause?.message})"
        }
    }

    private suspend fun loadBlocking(): RenderPanelState {
        // OPEN5: this whole method runs under the stall guard; [loadStage]
        // names where a stall happened. The manifest read keeps its own
        // wording (the stage comparison in [loadFailureText]).
        loadStage = STAGE_MANIFEST
        val rawManifest = try {
            storage.readText(manifestPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return RenderPanelState(
                isLoading = false,
                manifestError = renderErrorText(
                    "manifest unreadable (${e.javaClass.simpleName}: ${e.message})"
                )
            )
        }
        val manifest = BundleParser.parseText(rawManifest).getOrElse {
            return RenderPanelState(
                isLoading = false,
                manifestError = renderErrorText("manifest unreadable (${it.message})")
            )
        }
        val sorted = manifest.chapters.sortedBy { it.index }
        val rendered = HashSet<Int>()
        for ((pos, chapter) in sorted.withIndex()) {
            if (PlaybackQueue.isRenderedChapter(chapter)) rendered.add(pos)
        }
        loadStage = STAGE_PROGRESS
        val saved = try {
            progress.load(bookId).getOrNull()
        } catch (_: Exception) {
            null
        }
        val readingChapter = if (sorted.isEmpty()) {
            0
        } else {
            (saved?.chapterIndex ?: 0).coerceIn(0, sorted.size - 1)
        }
        val audioMs = HashMap<Int, Long?>()
        if (cachedManifestId != manifest.id) {
            // New manifest identity (re-import under the same book):
            // cached words may describe different text.
            audioMsByChapter.clear()
            cachedManifestId = manifest.id
        }
        for ((pos, chapter) in sorted.withIndex()) {
            if (pos in rendered) {
                audioMs[pos] = chapter.durationMs
                continue
            }
            // Unrendered chapters keep cached words across reloads
            // (text is immutable, so a cached count stays true) and
            // start unknown otherwise; the words pass fills the gaps
            // after first paint.
            audioMs[pos] = audioMsByChapter[pos]
        }
        audioMsByChapter = audioMs
        loadStage = STAGE_JOB
        val job = loadJob()
        val renderedSet = rendered.toSet()
        // VS5: staleness over the same manifest (rendered chapters read
        // one at a time, flags only; null for read-only books and books
        // with nothing rendered, so those rows show no stale UI).
        loadStage = STAGE_STALE
        val stale = try {
            StaleBookScan.scan(
                manifest = manifest,
                readChapterText = { rel ->
                    try {
                        storage.readText(join(bundleDir, rel))
                    } catch (_: Exception) {
                        null
                    }
                },
                globals = voices,
                versionOf = versionOf
            )
        } catch (_: Exception) {
            null
        }
        loadStage = STAGE_VOICES
        return RenderPanelState(
            isLoading = false,
            title = manifest.title,
            chapterCount = sorted.size,
            renderedCount = rendered.size,
            renderedPositions = rendered.sorted(),
            unrenderedPositions = sorted.indices.filter { it !in rendered },
            sortedNumbers = sorted.map { it.index },
            chapterStates = sorted.indices.associateWith { pos ->
                chapterStateFor(pos, pos in renderedSet, job)
            },
            staleStates = stale?.states ?: emptyMap(),
            staleSummary = stale?.summary,
            staleReadOnly = BookVoices.isReadOnly(manifest),
            readingChapter = readingChapter,
            manifest = manifest,
            jobState = job?.state,
            jobDone = job?.completedChapters?.size ?: 0,
            jobTotal = job?.plan?.orderedChapters?.size ?: 0,
            jobError = job?.error,
            jobCurrentNumber = job?.currentChapter?.let { pos -> sorted.getOrNull(pos)?.index },
            voicesLine = voicesSummary(
                narratorId = voices.voiceId(TtsRole.Narrator),
                dialogueId = voices.voiceId(TtsRole.Dialogue),
                narratorSpeed = voices.speed(TtsRole.Narrator),
                dialogueSpeed = voices.speed(TtsRole.Dialogue)
            ),
            isFileBook = !SafPaths.isSafPath(bundleDir)
        )
    }

    private fun wordsFor(textRel: String): Int? {
        if (textRel.isBlank()) return null
        return try {
            val raw = storage.readText(join(bundleDir, textRel))
            val chapter = ChapterTextLoader.parse(textRel, raw).getOrNull() ?: return null
            chapter.sentencesInOrder().sumOf { countWords(it.text) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Words pass over unrendered chapters (background fill after first
     * paint). Same reads as the old load-time loop, one chapter at a
     * time. Each pass builds its own map and swaps it in once, so
     * overlapping fills can only repeat identical work, never corrupt
     * shared state. The estimate recomputes once at the end (mid-fill
     * option changes already recompute rough).
     */
    private suspend fun fillWordCounts() {
        val current = _state.value
        val manifest = current.manifest ?: return
        val rendered = current.renderedPositions.toSet()
        val sorted = manifest.chapters.sortedBy { it.index }
        if (sorted.indices.all { pos -> pos in rendered || audioMsByChapter[pos] != null }) return
        val filled = HashMap<Int, Long?>()
        for ((pos, chapter) in sorted.withIndex()) {
            // Cancellation point (also the scheduler seam the phasing
            // test observes: no chapter is touched before this yields).
            yield()
            filled[pos] = if (pos in rendered) {
                chapter.durationMs
            } else {
                // Cached words survive reloads; only true gaps pay for
                // a read (refresh-after-read would re-read everything).
                audioMsByChapter[pos] ?: wordsFor(chapter.text)?.let(::audioMsForWords)
            }
        }
        audioMsByChapter = filled
        recomputeEstimate()
    }

    private fun loadJob(): RenderJob? {
        if (SafPaths.isSafPath(bundleDir)) return null
        return try {
            RenderStateStore.load(bundleDir, fileIo, noSleep).getOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun currentPlan(): RenderPlan {
        val current = _state.value
        return planForOption(
            bookId = bookId,
            chapterCount = current.chapterCount,
            readingChapter = current.readingChapter,
            option = current.option,
            nextN = current.nextN,
            isRendered = { pos -> pos in current.renderedPositions }
        )
    }

    private fun recomputeEstimate() {
        val current = _state.value
        if (current.isLoading || current.manifestError != null) return
        val plan = currentPlan()
        val estimate = computeRenderEstimate(plan.orderedChapters, audioMsByChapter)
        _state.value = current.copy(
            estimate = estimate,
            planSize = plan.orderedChapters.size
        )
    }

    private fun scopeName(option: RenderOption): String = when (option) {
        RenderOption.WHOLE_BOOK -> RenderService.SCOPE_WHOLE_BOOK
        RenderOption.FROM_HERE -> RenderService.SCOPE_FROM_HERE
        RenderOption.NEXT_N -> RenderService.SCOPE_NEXT_N
    }

    private fun join(dir: String, rel: String): String =
        dir.trimEnd('/') + '/' + rel.trimStart('/')

    companion object {
        private val ACTIVE_JOB_STATES = setOf(RenderJobState.QUEUED, RenderJobState.RUNNING)
        private const val START_WATCH_POLLS = 300
        private const val MANIFEST_FILE = "manifest.json"
        private const val STAGE_MANIFEST = "the manifest"
        private const val STAGE_PROGRESS = "your reading position"
        private const val STAGE_JOB = "the render job file"
        private const val STAGE_STALE = "the chapter voice check"
        private const val STAGE_VOICES = "voice settings"
    }
}

/**
 * RN9: render panel state (one immutable snapshot per load or option change).
 *
 * [sortedNumbers] maps 0-based positions to 1-based manifest `index`
 * values (file names, spool names, delete calls); [manifest] backs the
 * hub chapter map. [planSize] is the current option's chapter count.
 * [jobError] is the raw service reason (the panel maps it through
 * [renderErrorText] at display time); [error] is already plain.
 */
data class RenderPanelState(
    val isLoading: Boolean = true,
    val title: String = "",
    val chapterCount: Int = 0,
    val renderedCount: Int = 0,
    val renderedPositions: List<Int> = emptyList(),
    val unrenderedPositions: List<Int> = emptyList(),
    val sortedNumbers: List<Int> = emptyList(),
    val readingChapter: Int = 0,
    val option: RenderOption = RenderOption.WHOLE_BOOK,
    val nextN: Int = RenderPlanner.DEFAULT_NEXT_N,
    /** Per-chapter row states (positions to [ChapterRenderState]). */
    val chapterStates: Map<Int, ChapterRenderState> = emptyMap(),
    /**
     * VS5: per-chapter staleness (positions to [ChapterStaleState], every
     * chapter incl. unrendered). Empty when the scan found nothing to
     * show (read-only book, nothing rendered, manifest unreadable): rows
     * then show no stale badge.
     */
    val staleStates: Map<Int, ChapterStaleState> = emptyMap(),
    /** VS5: book staleness summary (null when [staleStates] is empty). */
    val staleSummary: BookStalenessSummary? = null,
    /** VS5: the book is read-only for voices (Scribe PC audio, legacy). */
    val staleReadOnly: Boolean = false,
    val estimate: RenderEstimateView = RenderEstimateView(),
    val planSize: Int = 0,
    val voicesLine: String = "",
    /** The user tapped Make audio and the job file has not appeared yet. */
    val startRequested: Boolean = false,
    val jobState: RenderJobState? = null,
    val jobDone: Int = 0,
    val jobTotal: Int = 0,
    val jobError: String? = null,
    /**
     * 1-based manifest `index` of the chapter now rendering (null when
     * idle; the job file knows chapters, not sentences, so the overlay
     * points at the live notification for sentences).
     */
    val jobCurrentNumber: Int? = null,
    val error: String? = null,
    val manifestError: String? = null,
    val manifest: Manifest? = null,
    val isFileBook: Boolean = true
)
