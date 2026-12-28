package app.auloud.player.library

import app.auloud.player.ingest.ImportPhase
import app.auloud.player.ingest.ImportProgress
import app.auloud.player.ingest.ImportReport
import app.auloud.player.ingest.IngestOutcome
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.auloud.player.playback.PdfSpeaking
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PdfSpeechStatus
import app.auloud.player.reader.OriginalPdfSource
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * IN8: EPUB import driver for the picker action (Slice 9).
 *
 * The activity picks a document (no permission needed) and hands this
 * ViewModel a [copySource] that materializes the picked bytes as a file;
 * the ViewModel copies, imports via [runImport] (production wires
 * `IngestPipeline.importEpub` with the books root, storage and library),
 * and publishes [ImportUiState]. The file [copySource] produces is
 * scratch-owned by the importer and deleted best-effort on every terminal
 * path (success, duplicate, failure, cancel); callers must only ever hand
 * over cache copies, never the user's original.
 *
 * Cancellation stays a state, never an outcome: [cancel] raises
 * `CancellationException` in the job (the pipeline deletes its own
 * residue) and the state becomes [ImportUiState.Cancelled]. Pipeline
 * `Failed` errors reach the screen through [ImportErrors] with the raw
 * file-plus-rule strings kept verbatim in the details.
 *
 * Single flight: [startImport] while a job is active is ignored (returns
 * false), so one state machine never mixes two books. Same-book
 * serialization below the UI lives in the pipeline ([ImportLocks]);
 * different books could import concurrently through direct pipeline
 * calls, but this screen does one at a time.
 *
 * API 24 safe: coroutines only. Plain class (like `VoiceAuditionViewModel`)
 * so JVM tests drive it with an injected scope and never need Main.
 */
typealias RunImport =
    suspend (
        epubFile: File,
        displayName: String,
        onProgress: suspend (ImportProgress) -> Unit
    ) -> IngestOutcome

/** True while a copy or import is running (Back must not drop it silently). */
val ImportUiState.isActive: Boolean
    get() = this is ImportUiState.Copying || this is ImportUiState.Importing

/** IN8: import screen states (thin Compose renders these, owns nothing). */
sealed interface ImportUiState {
    data object Idle : ImportUiState
    data class Copying(val displayName: String, val bytes: Long = 0) : ImportUiState
    data class Importing(
        val displayName: String,
        val chaptersDone: Int,
        val totalChapters: Int,
        val chapterTitle: String,
        /**
         * OPEN4: wall-clock ms of the last progress step (stamped at
         * start too), so the screen can name how long the bar has been
         * silent and which step it stopped on.
         */
        val lastEventAtMs: Long,
        val phase: ImportPhase? = null
    ) : ImportUiState
    data class Succeeded(val report: ImportReport) : ImportUiState
    data class AlreadyInLibrary(val bookId: String, val bundleDir: String) : ImportUiState
    data class Failed(
        val displayName: String,
        val headline: String,
        val details: List<String>
    ) : ImportUiState
    data object Cancelled : ImportUiState
}

/** Lines the import screen lists before "... and N more" (keep equal to ImportScreen's cap). */
internal const val MAX_LISTED_ON_SCREEN = 50

internal class PdfPreview(
    val source: OriginalPdfSource,
    initialPage: Int,
    val privateCopy: File? = null,
    private val savePage: (Int) -> Unit
) {
    @Volatile
    var page = initialPage
        private set
    private val firstFrame = CompletableDeferred<Unit>()
    val handoffState = PdfHandoffSessionState()

    private var valid = true
    var onInvalidated: () -> Unit = {}

    @Synchronized
    fun invalidate() {
        valid = false
        onInvalidated()
    }

    @Synchronized
    fun ifValid(action: () -> Unit) {
        if (valid) action()
    }

    @Synchronized
    fun isValid(): Boolean = valid

    fun shown(number: Int) = ifValid {
        page = number
        savePage(number)
        firstFrame.complete(Unit)
    }

    suspend fun awaitFrame() = firstFrame.await()
}

internal typealias PickDocument = suspend (
    progress: (Long) -> Unit,
    preview: suspend (PdfPreview) -> Unit
) -> File

internal data class PdfImportHandoffEvent(
    val bookId: String,
    val bundleDir: String,
    val isDuplicate: Boolean,
    val previewSessionId: String,
    val previewPage: Int,
    val sourceFile: File,
    val speechUpdatedAtMs: Long?,
    val isDismiss: Boolean,
    val sessionState: PdfHandoffSessionState,
    val afterSpeech: Boolean = false
)

internal typealias PdfImportHandoff = suspend (PdfImportHandoffEvent) -> Unit

class ImportViewModel internal constructor(
    private val runImport: RunImport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    externalScope: CoroutineScope? = null,
    /** OPEN4: stamp source for the silence line; tests pin it. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Overflow lines (past the 50 the screen lists) go here once per result; tests inject a spy. */
    private val logOverflow: (String) -> Unit = { android.util.Log.i("AuloudImport", it) },
    private val onPdfHandoff: PdfImportHandoff = {},
    private val speechStatusFlow: StateFlow<PdfSpeechStatus?> = PdfSpeechBridge.state
) : ViewModel() {

    private data class PendingPdfHandoff(
        val bookId: String,
        val bundleDir: String,
        val isDuplicate: Boolean,
        val preview: PdfPreview,
        val previewSessionId: String,
        val sourceFile: File,
        val sessionState: PdfHandoffSessionState
    )

    private val _state = MutableStateFlow<ImportUiState>(ImportUiState.Idle)
    val state: StateFlow<ImportUiState> = _state

    // viewModelScope outlives the activity (rotation keeps the import running);
    // it is only touched when no test scope is supplied.
    private val scope: CoroutineScope by lazy { externalScope ?: viewModelScope }

    private var job: Job? = null
    private var handoffJob: Job? = null
    private var trailingSpeechJob: Job? = null
    private var speechWatchJob: Job? = null
    private var pendingHandoff: PendingPdfHandoff? = null
    @Volatile
    private var observedSpeechSessionId: String? = null
    @Volatile
    private var observedSpeaking: PdfSpeaking? = null
    @Volatile
    private var observedSpeechAtMs: Long? = null
    private val _pdf = MutableStateFlow<PdfPreview?>(null)
    internal val pdf: StateFlow<PdfPreview?> = _pdf
    private var retryPick: (() -> Boolean)? = null

    internal fun retry() = retryPick?.invoke() ?: false

    internal fun verifiedPendingSessionRawId(): String? {
        val pending = pendingHandoff ?: return null
        if (!pending.sessionState.verifiedApplied) return null
        return previewRawSessionId(pending.previewSessionId)
    }

    /**
     * Starts copying [copySource] then importing it. Returns false without
     * doing anything when an import is already running. [displayName] is
     * the picker label shown on the progress screen.
     */
    fun startImport(displayName: String, copySource: suspend () -> File): Boolean =
        startPicked(displayName) { _, _ -> copySource() }

    internal fun startPicked(displayName: String, pick: PickDocument): Boolean {
        if (job?.isCompleted == false) return false
        retryPick = { startPicked(displayName, pick) }
        pendingHandoff = null
        stopSpeechWatch()
        _pdf.value?.invalidate()
        _state.value = ImportUiState.Copying(displayName)
        job = scope.launch(ioDispatcher) {
            var scratch: File? = null
            try {
                handoffJob?.join()
                val copied = try {
                    pick({ bytes ->
                        _state.value = ImportUiState.Copying(displayName, bytes)
                    }) { preview ->
                        currentCoroutineContext().ensureActive()
                        preview.onInvalidated = {
                            if (_pdf.compareAndSet(preview, null)) {
                                stopSpeechWatch()
                            }
                        }
                        _pdf.value = preview
                        startSpeechWatch(preview.source.viewportId)
                        preview.awaitFrame()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // Copy errors already name the file; do not prefix it twice.
                    val detail = e.message?.takeIf { it.startsWith(displayName) }
                        ?: "$displayName: cannot read picked file (${e.message})"
                    _state.value = ImportUiState.Failed(
                        displayName = displayName,
                        headline = "Could not read the picked file.",
                        details = listOf(detail)
                    )
                    return@launch
                }
                // The preview owns its copy across rotation, cancellation and process death.
                if (_pdf.value == null) scratch = copied
                currentCoroutineContext().ensureActive()
                _state.value = ImportUiState.Importing(displayName, 0, 0, "", clock())
                val outcome = runImport(copied, displayName) { progress ->
                    _state.value = ImportUiState.Importing(
                        displayName = displayName,
                        chaptersDone = progress.chaptersDone,
                        totalChapters = progress.totalChapters,
                        chapterTitle = progress.chapterTitle,
                        lastEventAtMs = clock(),
                        phase = progress.phase
                    )
                }
                when (outcome) {
                    is IngestOutcome.Imported -> {
                        logPast(MAX_LISTED_ON_SCREEN, "drop", outcome.report.drops)
                        logPast(MAX_LISTED_ON_SCREEN, "warning", outcome.report.warnings)
                        runOutcomeHandoff(
                            bookId = outcome.report.bookId,
                            bundleDir = outcome.report.bundleDir,
                            isDuplicate = false,
                            copied = copied
                        )
                    }
                    is IngestOutcome.Failed -> logPast(MAX_LISTED_ON_SCREEN, "detail", outcome.errors)
                    is IngestOutcome.Duplicate -> {
                        runOutcomeHandoff(
                            bookId = outcome.bookId,
                            bundleDir = outcome.bundleDir,
                            isDuplicate = true,
                            copied = copied
                        )
                    }
                }
                _state.value = when (outcome) {
                    is IngestOutcome.Imported -> ImportUiState.Succeeded(outcome.report)
                    is IngestOutcome.Duplicate ->
                        ImportUiState.AlreadyInLibrary(outcome.bookId, outcome.bundleDir)
                    is IngestOutcome.Failed -> ImportUiState.Failed(
                        displayName = displayName,
                        headline = ImportErrors.headlineForAll(outcome.errors),
                        details = outcome.errors.toList()
                    )
                }
            } catch (e: CancellationException) {
                pendingHandoff = null
                _state.value = ImportUiState.Cancelled
                throw e
            } catch (e: Exception) {
                pendingHandoff = null
                _state.value = ImportUiState.Failed(
                    displayName = displayName,
                    headline = "Import failed.",
                    details = listOf("$displayName: import failed (${e.message})")
                )
            } finally {
                // Only a published book needs further audible updates before dismissal.
                // A cancelled pick must not leave a collector running in its caller's scope.
                if (pendingHandoff == null) stopSpeechWatch()
                deleteScratch(scratch)
            }
        }.also { running ->
            running.invokeOnCompletion { cause ->
                // Cancellation can win before the dispatcher enters the job body.
                if (cause is CancellationException && job === running && _state.value.isActive) {
                    _state.value = ImportUiState.Cancelled
                }
            }
        }
        return true
    }

    private fun startSpeechWatch(sessionId: String?) {
        stopSpeechWatch()
        if (sessionId.isNullOrBlank()) return
        observedSpeechSessionId = sessionId
        observedSpeaking = null
        observedSpeechAtMs = null
        speechWatchJob = scope.launch(ioDispatcher) {
            speechStatusFlow.collect { status ->
                val speaking = status?.takeIf { it.id == sessionId && it.error == null }?.speaking
                if (speaking != null && speaking != observedSpeaking) {
                    observedSpeaking = speaking
                    observedSpeechAtMs = clock()
                } else if (speaking == null) {
                    observedSpeaking = null
                }
            }
        }
    }

    private fun stopSpeechWatch() {
        speechWatchJob?.cancel()
        speechWatchJob = null
        observedSpeechSessionId = null
        observedSpeaking = null
        observedSpeechAtMs = null
    }

    private fun currentSpeechTimestamp(sessionId: String): Long? {
        val status = speechStatusFlow.value
        val activeSpeaking = status?.takeIf { it.id == sessionId && it.error == null }?.speaking
        if (activeSpeaking != null &&
            (observedSpeechSessionId != sessionId || activeSpeaking != observedSpeaking)
        ) {
            observedSpeechSessionId = sessionId
            observedSpeaking = activeSpeaking
            observedSpeechAtMs = clock()
        }
        return observedSpeechAtMs.takeIf { observedSpeechSessionId == sessionId }
    }

    private suspend fun runOutcomeHandoff(
        bookId: String,
        bundleDir: String,
        isDuplicate: Boolean,
        copied: File
    ) {
        val preview = _pdf.value?.takeIf { it.isValid() } ?: return
        val sessionId = preview.source.viewportId ?: return
        val sourceFile = preview.privateCopy ?: copied
        val sessionState = preview.handoffState
        val event = PdfImportHandoffEvent(
            bookId = bookId,
            bundleDir = bundleDir,
            isDuplicate = isDuplicate,
            previewSessionId = sessionId,
            previewPage = preview.page,
            sourceFile = sourceFile,
            speechUpdatedAtMs = currentSpeechTimestamp(sessionId),
            isDismiss = false,
            sessionState = sessionState
        )
        try {
            onPdfHandoff(event)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort handoff must never fail a validated import or duplicate result.
        }
        pendingHandoff = PendingPdfHandoff(
            bookId = bookId,
            bundleDir = bundleDir,
            isDuplicate = isDuplicate,
            preview = preview,
            previewSessionId = sessionId,
            sourceFile = sourceFile,
            sessionState = sessionState
        )
    }

    private fun logPast(limit: Int, kind: String, items: List<String>) {
        items.drop(limit).forEach { logOverflow("$kind: $it") }
    }

    /** Cancels the running copy/import; the state becomes Cancelled. */
    fun cancel() {
        job?.cancel()
    }

    /**
     * Returns to Idle from a terminal state (the result screen's dismiss
     * action). Ignored while an import is running.
     */
    fun reset() {
        if (job?.isActive == true) return
        val pending = pendingHandoff
        pendingHandoff = null
        val finalPage = pending?.preview?.page
        val speechAtMs = pending?.let { currentSpeechTimestamp(it.previewSessionId) }
        stopSpeechWatch()
        _pdf.value?.invalidate()
        retryPick = null
        _state.value = ImportUiState.Idle
        if (pending != null && finalPage != null) {
            val event = PdfImportHandoffEvent(
                bookId = pending.bookId,
                bundleDir = pending.bundleDir,
                isDuplicate = pending.isDuplicate,
                previewSessionId = pending.previewSessionId,
                previewPage = finalPage,
                sourceFile = pending.sourceFile,
                speechUpdatedAtMs = speechAtMs,
                isDismiss = true,
                sessionState = pending.sessionState
            )
            val active = speechStatusFlow.value?.takeIf { it.id == event.previewSessionId && it.error == null }
            val previous = handoffJob
            handoffJob = scope.launch(ioDispatcher) {
                previous?.join()
                finishHandoff(event)
            }
            if (active != null) {
                // Wait independently so listening never blocks the next pick. Align once at
                // stop, not on every sentence. A newer library save still wins.
                val dismissal = handoffJob
                trailingSpeechJob?.cancel()
                trailingSpeechJob = scope.launch(ioDispatcher) {
                    var last = active.speaking
                    var audibleAt: Long? = null
                    speechStatusFlow.first { status ->
                        if (status == null || status.id != event.previewSessionId || status.error != null) {
                            true
                        } else {
                            if (status.speaking != null && status.speaking != last) {
                                last = status.speaking
                                audibleAt = clock()
                            }
                            false
                        }
                    }
                    dismissal?.join()
                    audibleAt?.let { finishHandoff(event.copy(speechUpdatedAtMs = it, afterSpeech = true)) }
                }
            }
        }
    }

    private suspend fun finishHandoff(event: PdfImportHandoffEvent) {
        try {
            onPdfHandoff(event)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A validated import stays available if its preview can no longer be opened.
        }
    }

    /** Cancels a running import when the ViewModel is finally dropped (not on rotation). */
    public override fun onCleared() {
        job?.cancel()
        stopSpeechWatch()
        handoffJob?.cancel()
        trailingSpeechJob?.cancel()
    }


    private fun deleteScratch(scratch: File?) {
        if (scratch == null) return
        try {
            scratch.delete()
        } catch (_: Exception) {
        }
    }
}
