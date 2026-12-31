package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.auloud.player.bundle.Manifest
import app.auloud.player.render.RenderServicePolicy
import app.auloud.player.tts.StreamFailure
import app.auloud.player.tts.StreamTextRange
import app.auloud.player.tts.StreamTtsDriver
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Seam over [PdfSpeechBridge] so JVM tests can observe or swap publication. */
internal interface PdfSpeechSink {
    fun publish(request: PdfSpeechRequest, page: Int, sid: Int, text: String)
    fun timedOut(request: PdfSpeechRequest)
    fun clear(request: PdfSpeechRequest)
    fun failed(request: PdfSpeechRequest, message: String)
}

internal object BridgePdfSpeechSink : PdfSpeechSink {
    override fun publish(request: PdfSpeechRequest, page: Int, sid: Int, text: String) =
        PdfSpeechBridge.publish(request, page, sid, text)

    override fun timedOut(request: PdfSpeechRequest) = PdfSpeechBridge.timedOut(request)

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

/** Main-thread owner of speech preparation, the attached voice and its replacement. */
@UnstableApi
internal class StreamSession(
    private val scope: CoroutineScope,
    private val host: StreamHost,
    private val saver: ProgressSaver,
    private val streamGap: StreamGapLock,
    private val buildChapter: suspend (
        bundlePath: String, manifest: Manifest, chapterPos: Int, startSid: Int?
    ) -> StreamBuildResult,
    private val voiceFactory: (
        driver: StreamTtsDriver,
        navigator: StreamNavigator,
        callbacks: StreamPlayerCallbacks,
    ) -> StreamVoice,
    private val isRenderRunning: (bundlePath: String) -> Boolean,
    private val sendRenderPause: (bookId: String?) -> Unit,
    private val sendRenderResume: (bookId: String?) -> Unit,
    private val streamFailureGate: StreamFailureGate = StreamFailureGate(),
    private val buildPdfPage: suspend (
        page: PdfSpeechPage, pageNumber: Int, pageCount: Int, startSid: Int?
    ) -> StreamBuildResult = { _, _, _, _ ->
        StreamBuildResult.Refused("stream unavailable")
    },
    private val pdfSink: PdfSpeechSink = BridgePdfSpeechSink,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val maxBlankPdfPages: Int = DEFAULT_MAX_BLANK_PDF_PAGES,
) {
    private data class ActivePdf(
        val request: PdfSpeechRequest,
        val page: Int,
        val text: String?,
    )

    /** Only the active voice may publish progress. */
    var streamPlayer: StreamVoice? = null
        private set

    // Still session-owned until another player actually takes its place.
    private var outgoing: StreamVoice? = null
    var streamChapterPos = -1
        private set
    var streamChapterSize = 0
        private set
    private var pausedRenderBook: String? = null
    private var selection: StreamSelection? = null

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
        if (outgoing?.asPlayer() === session) return true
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

    /** The service releases whichever player is still attached after MediaSession closes. */
    fun endGapAndReleaseDeferred() {
        ++streamSidGeneration
        buildJob?.cancel()
        buildJob = null
        streamGap.end()
        releaseDetachedOutgoing()
        clearActivePdf()
    }

    /** onDestroy: release the stream player unless it is the session's (released by the caller). */
    fun releaseDetached(session: Player?) {
        streamPlayer?.takeIf { it.asPlayer() !== session }?.let(::releaseStream)
        outgoing?.takeIf { it.asPlayer() !== session }?.let(::releaseStream)
        streamPlayer = null
        outgoing = null
    }

    /**
     * Start streaming [chapterPos] (manifest position) at [startSid] (null
     * means the chapter start). Refusals publish a message and
     * leave the rendered path paused. [stopOnRefusal] also abandons the load.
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
        val path = host.bundlePath ?: return
        val manifest = host.manifest ?: return
        beginReplacement(bookId, chapterPos, pdf = null)
        prepare(generation, stopOnRefusal = stopOnRefusal) {
            buildChapter(path, manifest, chapterPos, startSid)
        }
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
        beginReplacement(request.id, startPage, ActivePdf(request, startPage, null))
        streamGap.begin()
        prepare(generation, isAdvance = isAdvance) {
            preparePdfPage(request, startPage, startSid, direction)
        }
    }

    private suspend fun preparePdfPage(
        request: PdfSpeechRequest,
        startPage: Int,
        startSid: Int?,
        direction: Int,
    ): StreamBuildResult {
        var page = startPage
        var blanksSkipped = 0
        while (page in 1..request.pageCount) {
            currentCoroutineContext().ensureActive()
            val loaded = try {
                request.load(page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                return StreamBuildResult.Refused("Text access is restricted on page $page.")
            } catch (error: Exception) {
                val detail = error.message?.trim()?.takeIf { it.isNotEmpty() }
                return StreamBuildResult.Refused(detail ?: "Could not read page $page.")
            } catch (_: OutOfMemoryError) {
                return StreamBuildResult.Refused("Not enough memory to read page $page.")
            }
            if (loaded != null && loaded.sentences.any { it.text.isNotBlank() }) {
                val sid = startSid.takeIf { page == startPage }
                val result = buildPdfPage(loaded, page, request.pageCount, sid)
                return if (result is StreamBuildResult.Ready) {
                    result.copy(pdf = PreparedPdfPage(page, loaded.text))
                } else result
            }
            blanksSkipped++
            if (blanksSkipped > maxBlankPdfPages) {
                return StreamBuildResult.EndOfDocument
            }
            page += direction
        }
        return StreamBuildResult.EndOfDocument
    }

    private fun beginReplacement(bookId: String, position: Int, pdf: ActivePdf?) {
        retireCurrent(clearPdf = activePdf?.request !== pdf?.request)
        if (pdf != null || pausedRenderBook != bookId) pausedRenderBook = null
        streamBookId = bookId
        streamChapterPos = position
        activePdf = pdf
        StreamSidMonitor.start(bookId, position)
    }

    /**
     * Record ownership inside IO. Prompt cancellation can discard a return value
     * at either dispatcher switch, even after the builder handed us its driver.
     */
    private fun prepare(
        generation: Int,
        stopOnRefusal: Boolean = false,
        isAdvance: Boolean = false,
        build: suspend () -> StreamBuildResult,
    ) {
        val sidGeneration = streamSidGeneration
        val pdf = activePdf?.request
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var pending: StreamTtsDriver? = null
            var started = false
            var refusal: String? = null
            var endOfDocument = false
            try {
                val outcome = withTimeoutOrNull(StreamGapLock.TIMEOUT_MS) {
                    withContext(io) {
                        build().also { pending = (it as? StreamBuildResult.Ready)?.built?.driver }
                    }
                }
                if (generation != host.loadGeneration || sidGeneration != streamSidGeneration) return@launch
                buildJob = null
                when (outcome) {
                    null -> refusal = if (pdf == null) "Live speech timed out. Try this chapter again."
                        else "PDF speech preparation timed out. Select the passage again."
                    is StreamBuildResult.Refused -> refusal = outcome.message
                    StreamBuildResult.EndOfDocument -> {
                        if (isAdvance) endOfDocument = true else refusal = "No readable text on this page."
                    }
                    is StreamBuildResult.Ready -> {
                        refusal = attach(outcome, sidGeneration, isAdvance) { pending = null }
                        started = refusal == null
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                refusal = "Not enough memory for speech. Choose a smaller voice and try again."
            } catch (_: UnsatisfiedLinkError) {
                refusal = "Voice library unavailable. Choose another voice and try again."
            } catch (error: Exception) {
                Log.w(TAG, "stream preparation failed: ${error.javaClass.simpleName}")
                refusal = if (pdf == null) "Could not prepare live speech. Try this chapter again."
                    else "Could not prepare PDF speech."
            } finally {
                if (buildJob === coroutineContext[Job]) buildJob = null
                pending?.shutdownSafely()
                if (!started && sidGeneration == streamSidGeneration && scope.isActive) {
                    val current = generation == host.loadGeneration
                    val message = refusal.takeIf { current }
                    when {
                        pdf != null && message != null -> failPdf(pdf, message)
                        pdf != null && current && endOfDocument -> {
                            finishPdfCleanly(pdf)
                        }
                        else -> {
                            stopStreamPath(resumeRender = true, savePosition = false)
                            if (message != null) {
                                SkipNoticeMonitor.publish(message)
                                if (stopOnRefusal) host.abandonLoadedBook()
                            }
                        }
                    }
                }
            }
        }
        buildJob = job
        job.start()
    }

    /** From factory return onward the voice alone closes the driver, even on rollback. */
    private fun attach(
        result: StreamBuildResult.Ready,
        generation: Int,
        isAdvance: Boolean,
        transferred: () -> Unit,
    ): String? {
        val built = result.built
        val pdf = activePdf?.request
        if (pdf == null) {
            pauseRenderForStream(checkNotNull(host.bundlePath))
        } else {
            val page = checkNotNull(result.pdf)
            activePdf = ActivePdf(pdf, page.number, page.text)
            streamChapterPos = page.number
            StreamSidMonitor.start(pdf.id, page.number)
        }
        host.pauseRendered()
        val player = voiceFactory(built.driver, navigator, callbacks(generation, pdf))
        streamPlayer = player
        transferred()
        selection = built.selection
        streamChapterSize = built.input.sentences.size
        if (!player.load(built.input)) return "Speech unavailable. Could not load the text."
        host.setSessionPlayer(player.asPlayer())
        releaseDetachedOutgoing()
        if (pdf == null) saver.markSaved()
        player.play()
        if (generation != streamSidGeneration) return null
        // Play has either taken the speech lock or been refused focus.
        streamGap.end()
        if (pdf != null && !isAdvance && !player.isSpeaking) return "Audio focus unavailable."
        result.notice?.let(SkipNoticeMonitor::publish)
        return null
    }

    private val navigator = object : StreamNavigator {
        override fun onNextChapter() { advanceChapter(1) }
        override fun onPreviousChapter() { advanceChapter(-1) }
    }

    private fun callbacks(generation: Int, request: PdfSpeechRequest?) = object : StreamPlayerCallbacks {
        override fun onChapterDone() = onStreamChapterDone(generation)

        override fun onStreamFailed(failure: StreamFailure) = onStreamFailed(generation, failure)

        override fun onSidChanged(sid: Int) {
            if (generation != streamSidGeneration) return
            val book = streamBookId ?: return
            streamFailureGate.onSpoken()
            StreamSidMonitor.publish(book, streamChapterPos, sid)
            val pdf = activePdf ?: return
            pdf.text?.let { pdfSink.publish(pdf.request, pdf.page, sid, it) }
        }

        override fun onPausedSeek(sid: Int) {
            if (generation != streamSidGeneration || request != null) return
            StreamSidMonitor.publish(streamBookId ?: return, streamChapterPos, sid)
        }

        override fun onSpeechTimeout(sid: Int) {
            if (generation != streamSidGeneration) return
            if (request != null) {
                pdfSink.timedOut(request)
            } else {
                val book = streamBookId ?: return
                StreamSidMonitor.publish(book, streamChapterPos, sid)
                saver.launch(ProgressSavePolicy.SavePoint(book, streamChapterPos, 0L), "speech-timeout", sentenceSid = sid)
                SkipNoticeMonitor.publish("Live speech stopped responding. Press Play to retry.")
            }
        }

        override fun onWordRange(range: StreamTextRange?) {
            if (generation != streamSidGeneration) return
            StreamSidMonitor.publishWordRange(streamBookId ?: return, streamChapterPos, range)
        }

        override fun onStopped() {
            if (request == null || activePdf?.request !== request) return
            if (generation == streamSidGeneration || outgoing != null) finishPdfCleanly(request)
        }
    }

    private fun clearActivePdf() {
        val pdf = activePdf ?: return
        activePdf = null
        pdfSink.clear(pdf.request)
    }

    private fun finishPdfCleanly(request: PdfSpeechRequest) {
        if (activePdf?.request === request) activePdf = null
        stopStreamPath(resumeRender = false, clearPdf = false, savePosition = false)
        pdfSink.clear(request)
        host.stopService()
    }

    private fun failPdf(request: PdfSpeechRequest, message: String) {
        Log.w(TAG, "pdf stream failed id=${request.id}: $message")
        if (activePdf?.request === request) activePdf = null
        stopStreamPath(resumeRender = false, clearPdf = false, savePosition = false)
        pdfSink.failed(request, message)
        host.stopService()
    }

    /** D-134: pause a RUNNING render job for the stream (no-op otherwise). */
    private fun pauseRenderForStream(bundlePath: String) {
        if (pausedRenderBook != null) return
        val bookId = streamBookId ?: return
        try {
            if (isRenderRunning(bundlePath)) {
                sendRenderPause(bookId)
                pausedRenderBook = bookId
                Log.i(TAG, "render paused for stream")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w(TAG, "render pause check: ${e.message}")
        }
    }

    fun invalidateVoices(updated: StreamSelection? = null) {
        if (streamBookId == null || (updated != null && updated == selection)) return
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
        stopStreamPath(resumeRender = false)
    }

    /** End a stream, installing the paused fallback before releasing the outgoing attachment. */
    fun stopStreamPath(
        resumeRender: Boolean,
        clearPdf: Boolean = true,
        savePosition: Boolean = true,
    ) {
        retireCurrent(clearPdf, savePosition)
        streamGap.end()
        val owner = pausedRenderBook
        pausedRenderBook = null
        try {
            val previous = outgoing
            if (previous != null && previous.asPlayer() === host.sessionPlayer) host.attachRenderedPaused()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "stream fallback failed: ${error.message}")
        } finally {
            // If the host could not swap, keep the paused attachment alive.
            outgoing?.takeIf { it.isAdvancing }?.finishAdvance()
            releaseDetachedOutgoing()
            if (resumeRender && owner != null && RenderServicePolicy.resumeAfterStream(pausedByStream = true)) {
                sendRenderResume(owner)
            }
        }
    }

    private fun retireCurrent(clearPdf: Boolean, savePosition: Boolean = true) {
        ++streamSidGeneration
        val job = buildJob
        buildJob = null
        job?.cancel()
        val player = streamPlayer
        if (player != null && savePosition && activePdf == null) {
            StreamRoute.streamSaveOrNull(streamBookId, streamChapterPos, player.currentSid.value)?.let { save ->
                saver.launch(
                    ProgressSavePolicy.SavePoint(save.bookId, save.chapterPos, 0L),
                    "stream-stop",
                    sentenceSid = save.sid
                )
            }
        }
        if (clearPdf) clearActivePdf()
        streamPlayer = null
        selection = null
        streamChapterPos = -1
        streamChapterSize = 0
        streamBookId = null
        StreamSidMonitor.clear()
        releaseDetachedOutgoing()
        if (player != null) {
            if (player.asPlayer() === host.sessionPlayer) {
                outgoing = player
                player.retire()
            } else {
                releaseStream(player)
            }
        }
    }

    private fun releaseStream(player: StreamVoice) {
        try {
            player.release()
        } catch (e: Exception) {
            Log.w(TAG, "stream release: ${e.message}")
        }
    }

    private fun releaseDetachedOutgoing() {
        val previous = outgoing ?: return
        if (host.sessionPlayer === previous.asPlayer()) return
        outgoing = null
        releaseStream(previous)
    }

    /** A streamed chapter or PDF page played to its last sentence: keep going. */
    private fun onStreamChapterDone(generation: Int) {
        // Player and session work stays on the service scope (Main). A
        // late done from a stopped stream must not advance whatever
        // book runs now.
        scope.launch {
            if (generation != streamSidGeneration) return@launch
            val pdf = activePdf
            streamGap.begin()
            if (advanceChapter(1)) return@launch
            streamGap.end()
            streamPlayer?.finishAdvance()
            if (pdf != null) finishPdfCleanly(pdf.request) else saveStreamFinishedNow()
        }
    }

    /** The engine failed mid-chapter: message, save the spot, fall back. */
    private fun onStreamFailed(generation: Int, failure: StreamFailure) {
        scope.launch {
            if (generation != streamSidGeneration) return@launch
            Log.w(TAG, "stream failed: $failure")
            val message = when (failure) {
                StreamFailure.Transient -> PlaybackService.STREAM_FAILED_MESSAGE
                StreamFailure.Allocation -> "Not enough memory for speech. Choose a smaller voice and try again."
                StreamFailure.NativeLinkage -> "Voice library unavailable. Choose another voice and try again."
            }
            streamGap.end()
            val pdf = activePdf
            if (pdf != null) {
                failPdf(pdf.request, message)
                return@launch
            }
            SkipNoticeMonitor.publish(message)
            val bookId = streamBookId ?: host.currentBookId
            stopStreamPath(resumeRender = true)
            // WP12: a stream that keeps failing before speech stops here.
            if (bookId != null && streamFailureGate.onFailure(failure)) {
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
