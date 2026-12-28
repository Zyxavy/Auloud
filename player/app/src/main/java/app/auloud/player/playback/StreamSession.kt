package app.auloud.player.playback

import app.auloud.player.tts.StreamTextRange

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.auloud.player.bundle.Manifest
import app.auloud.player.render.RenderServicePolicy
import app.auloud.player.settings.debugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Seam over [PdfSpeechBridge] so JVM tests can observe or swap publication. */
internal interface PdfSpeechSink {
    fun publish(request: PdfSpeechRequest, page: Int, sid: Int, text: String)
    fun clear(request: PdfSpeechRequest)
    fun failed(request: PdfSpeechRequest, message: String)
}

internal object BridgePdfSpeechSink : PdfSpeechSink {
    override fun publish(request: PdfSpeechRequest, page: Int, sid: Int, text: String) =
        PdfSpeechBridge.publish(request, page, sid, text)

    override fun clear(request: PdfSpeechRequest) = PdfSpeechBridge.clear(request)

    override fun failed(request: PdfSpeechRequest, message: String) =
        PdfSpeechBridge.failed(request, message)
}

/**
 * What [StreamSession] needs from the service that owns it: the loaded-book
 * identity, the load generation, and the audible-path switches. All reads
 * and calls happen on the main thread, exactly as they did inside the
 * service.
 */
internal interface StreamHost {
    val currentBookId: String?
    /** Book whose manifest and bundle are actually attached. */
    val loadedBookId: String?
    val manifest: Manifest?
    val bundlePath: String?
    val loadGeneration: Int
    fun nextLoadGeneration(): Int
    /** The player the session currently holds (rendered or stream). */
    val sessionPlayer: Player?
    /** Manifest chapter position of the rendered item playing now (0 when none or unmapped). */
    fun renderedChapterPosOrZero(): Int
    /** Seek the rendered path at a manifest chapter (false when unmapped). */
    fun playRenderedChapter(chapterPos: Int, startMs: Long = 0L): Boolean
    /** A jump owns the pending stream chapter request: drop it. */
    fun clearPendingStreamChapter()
    fun setSessionPlayer(player: Player)
    /** Pause the rendered player (it stays attached or idles detached). */
    fun pauseRendered()
    /** Reattach the rendered player to the session, paused. */
    fun attachRenderedPaused()
    fun loadBook(bookId: String)
    /** A refused start that owns the load: forget the loaded book and stop the service. */
    fun abandonLoadedBook()
    fun stopService()
}

/**
 * ST4: the live-stream path, moved out of [PlaybackService] unchanged.
 *
 * Owns the stream player, the deferred (advancing) player, the sid
 * generation, the failure gate and the gap wake lock hand-off. Everything
 * runs on [scope] (Main); the generation checks and the rule that the
 * deferred player is released only after the next one is attached are
 * kept exactly as they were.
 */
@UnstableApi
internal class StreamSession(
    private val scope: CoroutineScope,
    private val host: StreamHost,
    private val saver: ProgressSaver,
    private val streamGap: StreamGapLock,
    private val buildChapter: suspend (
        bundlePath: String, manifest: Manifest, chapterPos: Int, startSid: Int?
    ) -> BuiltStream?,
    private val voiceFactory: (
        driver: app.auloud.player.tts.StreamTtsDriver,
        navigator: StreamNavigator,
        callbacks: StreamPlayerCallbacks,
    ) -> StreamVoice,
    private val isRenderRunning: (bundlePath: String) -> Boolean,
    private val sendRenderPause: (bookId: String?) -> Unit,
    private val sendRenderResume: (bookId: String?) -> Unit,
    private val streamFailureGate: StreamFailureGate = StreamFailureGate(),
    private val buildPdfPage: suspend (
        page: PdfSpeechPage, pageNumber: Int, pageCount: Int, startSid: Int?
    ) -> PdfStreamBuildResult = { _, _, _, _ ->
        PdfStreamBuildResult.Refused("stream unavailable")
    },
    private val pdfSink: PdfSpeechSink = BridgePdfSpeechSink,
    private val maxBlankPdfPages: Int = DEFAULT_MAX_BLANK_PDF_PAGES,
) {
    private data class ActivePdf(
        val request: PdfSpeechRequest,
        val page: Int,
        val text: String?,
    )

    private sealed interface PdfPageFetch {
        data class Loaded(val pageNumber: Int, val page: PdfSpeechPage) : PdfPageFetch
        data object EndOfDocument : PdfPageFetch
        data class Failed(val message: String) : PdfPageFetch
    }

    private sealed interface PdfPageBuildOutcome {
        data class Ready(val pageNumber: Int, val page: PdfSpeechPage, val built: BuiltStream) : PdfPageBuildOutcome
        data object EndOfDocument : PdfPageBuildOutcome
        data class Failed(val message: String) : PdfPageBuildOutcome
    }
    /**
     * Live-stream path state (null player when the rendered path is
     * attached). [streamChapterPos] is the manifest chapter position;
     * [streamPausedRender] records a D-134 pause for the render resume.
     */
    var streamPlayer: StreamVoice? = null
        private set

    // A2: previous chapter's player, kept reporting while the next one builds.
    private var deferredStream: StreamVoice? = null
    var streamChapterPos = -1
        private set
    var streamChapterSize = 0
        private set
    private var streamPausedRender = false

    /** Book the active stream belongs to (render-resume scoping, D-134). */
    var streamBookId: String? = null
        private set

    /** Drops late sid callbacks from a stream that was already replaced. */
    private var streamSidGeneration = 0

    /** In-flight IO build (chapter or PDF page), cancelled immediately on stop or switch. */
    private var buildJob: Job? = null

    /** Isolated on-demand PDF preview state; null whenever playing a library book or idle. */
    private var activePdf: ActivePdf? = null

    val isPdfActive: Boolean get() = activePdf != null

    /** The stream player when it is the one attached to [session], else null. */
    fun attachedTo(session: Player?): StreamVoice? =
        streamPlayer?.takeIf { it.asPlayer() === session }

    fun isAttached(session: Player?): Boolean = attachedTo(session) != null

    /** Only user starts reset the gate; the automatic reload path does not come through here. */
    fun resetFailureGate() = streamFailureGate.reset()

    /**
     * Sentence spot of the attached stream, or null when [session] is not the
     * stream (or nothing is savable). Mirrors the rendered destroy capture.
     */
    fun attachedSaveOrNull(session: Player?): StreamRoute.StreamSave? {
        if (activePdf != null) return null
        return attachedTo(session)?.let {
            StreamRoute.streamSaveOrNull(
                streamBookId ?: host.currentBookId,
                streamChapterPos,
                it.currentSid.value
            )
        }
    }

    /**
     * ST4: when the stream is the attached player, saves its sentence sid
     * (position 0 plus the IN1 column), never milliseconds. True when the
     * stream owns the save (even if there was nothing to write).
     */
    fun saveAttached(session: Player, reason: String): Boolean {
        val stream = attachedTo(session) ?: return false
        if (activePdf != null) return true
        val save = StreamRoute.streamSaveOrNull(
            streamBookId ?: host.currentBookId, streamChapterPos, stream.currentSid.value
        ) ?: return true
        saver.launch(
            ProgressSavePolicy.SavePoint(save.bookId, save.chapterPos, 0L),
            "stream-$reason",
            sentenceSid = save.sid
        )
        return true
    }

    /** onDestroy: the gap lock, any deferred player and any PDF preview end together. */
    fun endGapAndReleaseDeferred() {
        buildJob?.cancel()
        buildJob = null
        streamGap.end()
        releaseDeferredStream()
        clearActivePdf()
    }

    /** onDestroy: release the stream player unless it is the session's (released by the caller). */
    fun releaseDetached(session: Player?) {
        try {
            streamPlayer?.takeIf { it.asPlayer() !== session }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "stream release: ${e.message}")
        }
        streamPlayer = null
    }

    /**
     * Start streaming [chapterPos] (manifest position) at [startSid] (null
     * means the chapter start). Refusals publish a message and return
     * without touching the attached player unless [stopOnRefusal].
     */
    fun startStreamChapter(
        bookId: String,
        chapterPos: Int,
        startSid: Int?,
        generation: Int,
        stopOnRefusal: Boolean,
    ) {
        val opened = StreamSidMonitor.openedBookId
        if (opened != null && opened != bookId) {
            // Before stopStreamPath: a stale start must not kill the
            // stream of the book the reader is actually on.
            Log.i(TAG, "stream start skipped for book=$bookId; reader on $opened")
            return
        }
        if (host.loadedBookId != bookId) {
            // The attached manifest belongs to another book (or none).
            // Starting now would speak the previous book's text.
            Log.i(TAG, "stream start skipped for book=$bookId; loaded=${host.loadedBookId ?: "none"}")
            return
        }
        stopStreamPath(resumeRender = false, deferRelease = streamPlayer?.isAdvancing == true)
        val sidGeneration = streamSidGeneration
        // Claim the book before the build so opening another book can
        // cancel this start (stopStreamPath bumps the generation).
        streamBookId = bookId
        streamChapterPos = chapterPos
        // Claim it for the reader (and the open-other-book check) before
        // the TTS build, which can take seconds.
        StreamSidMonitor.start(bookId, chapterPos)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val bundlePath = host.bundlePath
            val manifest = host.manifest
            if (bundlePath == null || manifest == null) {
                if (buildJob === coroutineContext[Job]) buildJob = null
                if (sidGeneration == streamSidGeneration) {
                    streamBookId = null
                    streamChapterPos = -1
                    StreamSidMonitor.clear()
                }
                return@launch
            }
            // Timing via logcat timestamps: SystemClock is not mockable in this class's JVM tests.
            debugLog(TAG) { "stream build start chapter=$chapterPos" }
            var pending: BuiltStream? = null
            val built = try {
                withContext(Dispatchers.IO) {
                    buildChapter(bundlePath, manifest, chapterPos, startSid).also { pending = it }
                }
            } catch (cancelled: CancellationException) {
                // Cancellation can win after IO builds the driver but before Main receives it.
                pending?.driver?.shutdown()
                if (buildJob === coroutineContext[Job]) buildJob = null
                throw cancelled
            }
            if (buildJob === coroutineContext[Job]) buildJob = null
            debugLog(TAG) { "stream build done ok=${built != null}" }
            if (generation != host.loadGeneration || sidGeneration != streamSidGeneration) {
                try {
                    built?.driver?.shutdown()
                } catch (_: Exception) {
                }
                return@launch
            }
            if (built == null) {
                releaseDeferredStream()
                streamGap.end()
                streamBookId = null
                streamChapterPos = -1
                streamChapterSize = 0
                StreamSidMonitor.clear()
                if (stopOnRefusal) host.abandonLoadedBook()
                return@launch
            }
            pauseRenderForStream(bundlePath)
            host.pauseRendered()
            val player = voiceFactory(
                built.driver,
                object : StreamNavigator {
                    override fun onNextChapter() {
                        advanceChapter(1)
                    }

                    override fun onPreviousChapter() {
                        advanceChapter(-1)
                    }
                },
                object : StreamPlayerCallbacks {
                    override fun onChapterDone() {
                        onStreamChapterDone(sidGeneration)
                    }

                    override fun onStreamFailed() {
                        onStreamFailed(sidGeneration)
                    }

                    override fun onSidChanged(sid: Int) {
                        // Already on Main (StreamPlayer posts driver callbacks);
                        // the launch keeps the generation check, the book read
                        // and the write ordered after any pending stop.
                        scope.launch {
                            if (sidGeneration != streamSidGeneration) return@launch
                            streamGap.end()
                            streamFailureGate.onSpoken()
                            val book = streamBookId ?: return@launch
                            StreamSidMonitor.publish(book, streamChapterPos, sid)
                        }
                    }

                    override fun onWordRange(range: StreamTextRange?) {
                        if (sidGeneration != streamSidGeneration) return
                        val book = streamBookId ?: return
                        StreamSidMonitor.publishWordRange(book, streamChapterPos, range)
                    }
                }
            )
            selection = built.selection
            streamPlayer = player
            streamChapterSize = built.input.sentences.size
            host.setSessionPlayer(player.asPlayer())
            releaseDeferredStream()
            if (!player.load(built.input)) {
                refuseStream("stream unavailable (chapter failed to load)")
                stopStreamPath(resumeRender = false)
                if (stopOnRefusal) host.stopService()
                return@launch
            }
            saver.markSaved()
            Log.i(TAG, "stream start book=$bookId chapter=$chapterPos sid=$startSid")
            player.play()
            // Refused focus leaves it paused: no speech is coming to end the gap.
            if (!player.isSpeaking) streamGap.end()
        }
        buildJob = job
        job.start()
    }

    /**
     * WP24 (PDF5): isolated on-demand preview speech for a selected PDF passage.
     * Never writes to Room or creates a bundle/manifest entry.
     */
    fun startPdfSpeech(request: PdfSpeechRequest, generation: Int) {
        if (request.page !in 1..request.pageCount || request.sid < 1) {
            failPdf(request, "Cannot read this PDF page.")
            return
        }
        startPdfPage(
            request = request,
            startPage = request.page,
            startSid = request.sid,
            direction = 1,
            generation = generation,
            isAdvance = false,
        )
    }

    private fun startPdfPage(
        request: PdfSpeechRequest,
        startPage: Int,
        startSid: Int?,
        direction: Int,
        generation: Int,
        isAdvance: Boolean,
    ) {
        val sameRequest = activePdf?.request === request
        val deferRelease = sameRequest && streamPlayer?.isAdvancing == true
        stopStreamPath(
            resumeRender = false,
            deferRelease = deferRelease,
            clearPdf = !sameRequest,
            savePosition = !sameRequest,
        )
        val sidGeneration = streamSidGeneration
        // Cover first startup and manual skips as well as automatic advances.
        streamGap.begin()
        streamBookId = request.id
        streamChapterPos = startPage
        activePdf = ActivePdf(request, startPage, null)
        StreamSidMonitor.start(request.id, startPage)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var pending: BuiltStream? = null
            val outcome = try {
                withTimeoutOrNull(StreamGapLock.TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        when (val fetched = fetchReadablePdfPage(request, startPage, direction)) {
                            is PdfPageFetch.Loaded -> {
                                val effectiveSid = startSid.takeIf { fetched.pageNumber == startPage }
                                when (val built = buildPdfPage(fetched.page, fetched.pageNumber, request.pageCount, effectiveSid)) {
                                    is PdfStreamBuildResult.Ready -> {
                                        pending = built.built
                                        PdfPageBuildOutcome.Ready(fetched.pageNumber, fetched.page, built.built)
                                    }
                                    is PdfStreamBuildResult.Refused -> PdfPageBuildOutcome.Failed(built.message)
                                }
                            }
                            PdfPageFetch.EndOfDocument -> PdfPageBuildOutcome.EndOfDocument
                            is PdfPageFetch.Failed -> PdfPageBuildOutcome.Failed(fetched.message)
                        }
                    }
                } ?: run {
                    runCatching { pending?.driver?.shutdown() }
                    PdfPageBuildOutcome.Failed("PDF speech preparation timed out. Select the passage again.")
                }
            } catch (cancelled: CancellationException) {
                runCatching { pending?.driver?.shutdown() }
                if (buildJob === coroutineContext[Job]) buildJob = null
                throw cancelled
            } catch (_: Exception) {
                runCatching { pending?.driver?.shutdown() }
                PdfPageBuildOutcome.Failed("Could not prepare PDF speech.")
            }
            if (buildJob === coroutineContext[Job]) buildJob = null
            if (generation != host.loadGeneration || sidGeneration != streamSidGeneration) {
                if (outcome is PdfPageBuildOutcome.Ready) {
                    runCatching { outcome.built.driver.shutdown() }
                }
                return@launch
            }
            when (outcome) {
                PdfPageBuildOutcome.EndOfDocument -> {
                    deferredStream?.finishAdvance()
                    if (isAdvance) {
                        finishPdfCleanly(request)
                    } else {
                        failPdf(request, "No readable text on this page.")
                    }
                }
                is PdfPageBuildOutcome.Failed -> failPdf(request, outcome.message)
                is PdfPageBuildOutcome.Ready -> attachPdfPlayer(
                    request = request,
                    pageNumber = outcome.pageNumber,
                    page = outcome.page,
                    built = outcome.built,
                    sidGeneration = sidGeneration,
                    isAdvance = isAdvance,
                )
            }
        }
        buildJob = job
        job.start()
    }

    private suspend fun fetchReadablePdfPage(
        request: PdfSpeechRequest,
        startPage: Int,
        direction: Int,
    ): PdfPageFetch {
        var page = startPage
        var blanksSkipped = 0
        while (page in 1..request.pageCount) {
            currentCoroutineContext().ensureActive()
            val loaded = try {
                request.load(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                return PdfPageFetch.Failed("Text access is restricted on page $page.")
            } catch (error: Exception) {
                val detail = error.message?.trim()?.takeIf { it.isNotEmpty() }
                return PdfPageFetch.Failed(detail ?: "Could not read page $page.")
            } catch (_: OutOfMemoryError) {
                return PdfPageFetch.Failed("Not enough memory to read page $page.")
            }
            if (loaded != null && loaded.sentences.any { it.text.isNotBlank() }) {
                return PdfPageFetch.Loaded(page, loaded)
            }
            blanksSkipped++
            if (blanksSkipped > maxBlankPdfPages) {
                return PdfPageFetch.EndOfDocument
            }
            page += direction
        }
        return PdfPageFetch.EndOfDocument
    }

    private fun attachPdfPlayer(
        request: PdfSpeechRequest,
        pageNumber: Int,
        page: PdfSpeechPage,
        built: BuiltStream,
        sidGeneration: Int,
        isAdvance: Boolean,
    ) {
        host.pauseRendered()
        activePdf = ActivePdf(request, pageNumber, page.text)
        streamChapterPos = pageNumber
        StreamSidMonitor.start(request.id, pageNumber)
        val player = voiceFactory(
            built.driver,
            object : StreamNavigator {
                override fun onNextChapter() {
                    advanceChapter(1)
                }

                override fun onPreviousChapter() {
                    advanceChapter(-1)
                }
            },
            object : StreamPlayerCallbacks {
                override fun onChapterDone() {
                    onStreamChapterDone(sidGeneration)
                }

                override fun onStreamFailed() {
                    onStreamFailed(sidGeneration)
                }

                override fun onSidChanged(sid: Int) {
                    scope.launch {
                        if (sidGeneration != streamSidGeneration) return@launch
                        streamGap.end()
                        streamFailureGate.onSpoken()
                        val pdf = activePdf ?: return@launch
                        if (pdf.request !== request || pdf.page != pageNumber) return@launch
                        val text = pdf.text ?: return@launch
                        StreamSidMonitor.publish(request.id, pageNumber, sid)
                        pdfSink.publish(request, pageNumber, sid, text)
                    }
                }

                override fun onWordRange(range: StreamTextRange?) {
                    if (sidGeneration != streamSidGeneration) return
                    val pdf = activePdf ?: return
                    if (pdf.request !== request || pdf.page != pageNumber) return
                    StreamSidMonitor.publishWordRange(request.id, pageNumber, range)
                }

                // Seeking while paused has not spoken the new sentence yet.
                override fun onPausedSeek(sid: Int) = Unit

                override fun onStopped() {
                    scope.launch {
                        val pdf = activePdf ?: return@launch
                        if (pdf.request !== request) return@launch
                        if (sidGeneration != streamSidGeneration && deferredStream == null) return@launch
                        finishPdfCleanly(request)
                    }
                }
            }
        )
        selection = built.selection
        streamPlayer = player
        streamChapterSize = built.input.sentences.size
        host.setSessionPlayer(player.asPlayer())
        releaseDeferredStream()
        if (!player.load(built.input)) {
            failPdf(request, "stream unavailable (page failed to load)")
            return
        }
        Log.i(TAG, "pdf stream start id=${request.id} page=$pageNumber sid=${built.input.startSid}")
        player.play()
        // StreamPlayer owns its lock from play through pause, stop or completion.
        streamGap.end()
        if (!player.isSpeaking && !isAdvance) failPdf(request, "Audio focus unavailable.")
    }

    private fun clearActivePdf() {
        val pdf = activePdf ?: return
        activePdf = null
        pdfSink.clear(pdf.request)
    }

    private fun finishPdfCleanly(request: PdfSpeechRequest) {
        if (activePdf?.request === request) activePdf = null
        host.attachRenderedPaused()
        stopStreamPath(resumeRender = false, clearPdf = false, savePosition = false)
        pdfSink.clear(request)
        host.stopService()
    }

    private fun failPdf(request: PdfSpeechRequest, message: String) {
        Log.w(TAG, "pdf stream failed id=${request.id}: $message")
        if (activePdf?.request === request) activePdf = null
        host.attachRenderedPaused()
        stopStreamPath(resumeRender = false, clearPdf = false, savePosition = false)
        pdfSink.failed(request, message)
        host.stopService()
    }


    /** D-134: pause a RUNNING render job for the stream (no-op otherwise). */
    private fun pauseRenderForStream(bundlePath: String) {
        streamPausedRender = false
        try {
            if (isRenderRunning(bundlePath)) {
                sendRenderPause(host.currentBookId)
                streamPausedRender = true
                Log.i(TAG, "render paused for stream")
            }
        } catch (e: Exception) {
            Log.w(TAG, "render pause check: ${e.message}")
        }
    }


    private var selection: StreamSelection? = null

    fun invalidateVoices(updated: StreamSelection? = null) {
        if (streamBookId == null || (updated != null && updated == selection)) return
        host.attachRenderedPaused()
        stopStreamPath(resumeRender = true)
        host.abandonLoadedBook()
    }

    /**
     * Opening [openBookId] stops a stream owned by a different book.
     * Same-book opens (returning from the hub) leave it playing.
     */
    fun stopStreamIfOtherBook(openBookId: String?) {
        val streaming = streamBookId ?: return
        if (openBookId == null || streaming == openBookId) return
        Log.i(TAG, "stop stream book=$streaming for opened book=$openBookId")
        val attached = streamPlayer != null
        stopStreamPath(resumeRender = false)
        if (attached) {
            host.attachRenderedPaused()
        }
    }

    /**
     * Leave the stream path. [resumeRender] resumes a D-134-paused job;
     * callers staying inside streamed chapters pass false (the job stays
     * paused across them), callers returning to rendered listening pass
     * true. Always saves the sentence spot first.
     */
    fun stopStreamPath(
        resumeRender: Boolean,
        deferRelease: Boolean = false,
        clearPdf: Boolean = true,
        savePosition: Boolean = true,
    ) {
        val pendingJob = buildJob
        buildJob = null
        pendingJob?.cancel()
        releaseDeferredStream()
        // The gap lock stays through an advance into the next chapter.
        if (!deferRelease) streamGap.end()
        val player = streamPlayer
        val chapterPos = streamChapterPos
        // The stream's own book, not whichever book was loaded last.
        val bookId = streamBookId ?: host.currentBookId
        val wasPdf = activePdf != null
        if (clearPdf) clearActivePdf()
        // Also invalidates an in-flight start, which has no player yet.
        ++streamSidGeneration
        streamPlayer = null
        selection = null
        streamChapterPos = -1
        streamChapterSize = 0
        streamBookId = null
        StreamSidMonitor.clear()
        if (player != null) {
            val sid = try {
                player.currentSid.value
            } catch (_: Exception) {
                null
            }
            // sid survives release: save by value, not via the player.
            if (bookId != null && savePosition && !wasPdf) {
                StreamRoute.streamSaveOrNull(bookId, chapterPos, sid)?.let { save ->
                    saver.launch(
                        ProgressSavePolicy.SavePoint(save.bookId, save.chapterPos, 0L),
                        "stream-stop",
                        sentenceSid = save.sid
                    )
                }
            }
            // A2: an advancing player keeps the session foreground until the
            // next stream player is attached (or the start is refused).
            if (deferRelease) {
                player.retireSystemSpeech()
                deferredStream = player
            } else {
                releaseStream(player)
            }
        }
        if (resumeRender && streamPausedRender && !wasPdf &&
            RenderServicePolicy.resumeAfterStream(pausedByStream = true)
        ) {
            sendRenderResume(bookId)
        }
        streamPausedRender = false
    }

    private fun releaseStream(player: StreamVoice) {
        try {
            player.release()
        } catch (e: Exception) {
            Log.w(TAG, "stream release: ${e.message}")
        }
    }

    private fun releaseDeferredStream() {
        deferredStream?.let(::releaseStream)
        deferredStream = null
    }


    /** A streamed chapter or PDF page played to its last sentence: keep going. */
    private fun onStreamChapterDone(generation: Int) {
        // Player and session work stays on the service scope (Main). A
        // late done from a stopped stream must not advance whatever
        // book runs now.
        scope.launch {
            if (generation != streamSidGeneration) return@launch
            val pdf = activePdf
            if (pdf != null) {
                streamGap.begin()
                if (!advanceChapter(1)) {
                    streamGap.end()
                    streamPlayer?.finishAdvance()
                    finishPdfCleanly(pdf.request)
                }
                return@launch
            }
            streamGap.begin()
            if (!advanceChapter(1)) {
                streamGap.end()
                // Real end of the book: now the player may report ended.
                streamPlayer?.finishAdvance()
                saveStreamFinishedNow()
            }
        }
    }

    /** The engine failed mid-chapter: message, save the spot, fall back. */
    private fun onStreamFailed(generation: Int) {
        scope.launch {
            if (generation != streamSidGeneration) return@launch
            Log.w(TAG, "stream failed")
            streamGap.end()
            val pdf = activePdf
            if (pdf != null) {
                failPdf(pdf.request, PlaybackService.STREAM_FAILED_MESSAGE)
                return@launch
            }
            SkipNoticeMonitor.publish(PlaybackService.STREAM_FAILED_MESSAGE)
            val bookId = streamBookId ?: host.currentBookId
            stopStreamPath(resumeRender = true)
            // WP12: a stream that keeps failing before speech stops here.
            if (bookId != null && streamFailureGate.onFailure()) {
                host.loadBook(bookId)
            }
        }
    }

    /** Finished save for a book whose last chapter streamed (sid-based). */
    private fun saveStreamFinishedNow() {
        val bookId = streamBookId ?: host.currentBookId ?: return
        val manifest = host.manifest ?: return
        val count = manifest.chapters.size
        if (count <= 0 || streamChapterPos != count - 1) return
        val player = streamPlayer ?: return
        val sid = try {
            player.currentSid.value
        } catch (_: Exception) {
            null
        } ?: return
        stopStreamPath(resumeRender = true)
        saver.launch(
            ProgressSavePolicy.SavePoint(bookId, count - 1, 0L),
            "end-of-book",
            finished = true,
            sentenceSid = sid
        )
    }

    /**
     * Step one chapter in [direction] across the audible path boundary.
     * True when the chapter changed (callers skip their own end handling);
     * false at the book ends or when the target refuses.
     */
    fun advanceChapter(direction: Int): Boolean {
        val pdf = activePdf
        if (pdf != null) {
            if (direction != 1 && direction != -1) return false
            val nextPage = pdf.page + direction
            if (nextPage !in 1..pdf.request.pageCount) return false
            startPdfPage(
                request = pdf.request,
                startPage = nextPage,
                startSid = null,
                direction = direction,
                generation = host.nextLoadGeneration(),
                isAdvance = true,
            )
            return true
        }
        // During a load the attached manifest is still the old book's.
        if (host.loadedBookId != host.currentBookId) return false
        val manifest = host.manifest ?: return false
        val ordered = manifest.chapters.sortedBy { it.index }
        val currentPos = if (isAttached(host.sessionPlayer)) {
            streamChapterPos
        } else {
            host.renderedChapterPosOrZero()
        }
        val rendered = ordered.map { PlaybackQueue.isRenderedChapter(it) }
        val next = try {
            StreamRoute.advance(currentPos, rendered, direction)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return false
        val bookId = host.currentBookId ?: return false
        when (next.target) {
            StreamRoute.Target.Rendered -> {
                stopStreamPath(resumeRender = true)
                if (!host.playRenderedChapter(next.chapterPos)) return false
            }
            StreamRoute.Target.Streamed -> {
                try {
                    host.pauseRendered()
                } catch (e: Exception) {
                    Log.w(TAG, "exo pause for stream: ${e.message}")
                }
                startStreamChapter(bookId, next.chapterPos, null, host.nextLoadGeneration(), stopOnRefusal = false)
            }
        }
        return true
    }

    /**
     * ST5: reader chapter jump inside the loaded book. Unrendered chapters
     * move the stream; rendered chapters move the rendered path; anything
     * else (out of range, no manifest) is ignored.
     */
    fun jumpStreamToChapter(chapterPos: Int, startSid: Int? = null, startMs: Long? = null) {
        val bookId = host.currentBookId ?: return
        if (host.loadedBookId != bookId) return
        val manifest = host.manifest ?: return
        if (chapterPos < 0 || chapterPos >= manifest.chapters.size) return
        host.clearPendingStreamChapter()
        if (isRenderedAt(manifest, chapterPos)) {
            stopStreamPath(resumeRender = true)
            host.playRenderedChapter(chapterPos, startMs ?: 0L)
            return
        }
        stopStreamPath(resumeRender = false)
        startStreamChapter(bookId, chapterPos, startSid, host.nextLoadGeneration(), stopOnRefusal = false)
    }

    internal companion object {
        private const val TAG = "AuloudPlayback"
        /** Caps consecutive blank PDF pages scanned during one advance. */
        const val DEFAULT_MAX_BLANK_PDF_PAGES = 50
    }
}

/** True when the manifest chapter at [chapterPos] has rendered audio. */
internal fun isRenderedAt(manifest: Manifest, chapterPos: Int): Boolean {
    val chapter = manifest.chapters.sortedBy { it.index }.getOrNull(chapterPos)
        ?: return false
    return PlaybackQueue.isRenderedChapter(chapter)
}
