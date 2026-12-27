package app.auloud.player.library

import app.auloud.player.ingest.ImportPhase
import app.auloud.player.ingest.ImportProgress
import app.auloud.player.ingest.ImportReport
import app.auloud.player.ingest.IngestOutcome
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
    var page = initialPage
        private set
    private val firstFrame = CompletableDeferred<Unit>()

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

class ImportViewModel(
    private val runImport: RunImport,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    externalScope: CoroutineScope? = null,
    /** OPEN4: stamp source for the silence line; tests pin it. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** Overflow lines (past the 50 the screen lists) go here once per result; tests inject a spy. */
    private val logOverflow: (String) -> Unit = { android.util.Log.i("AuloudImport", it) }
) : ViewModel() {

    private val _state = MutableStateFlow<ImportUiState>(ImportUiState.Idle)
    val state: StateFlow<ImportUiState> = _state

    // viewModelScope outlives the activity (rotation keeps the import running);
    // it is only touched when no test scope is supplied.
    private val scope: CoroutineScope by lazy { externalScope ?: viewModelScope }

    private var job: Job? = null
    private val _pdf = MutableStateFlow<PdfPreview?>(null)
    internal val pdf: StateFlow<PdfPreview?> = _pdf
    private var retryPick: (() -> Boolean)? = null

    internal fun retry() = retryPick?.invoke() ?: false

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
        _pdf.value?.invalidate()
        _state.value = ImportUiState.Copying(displayName)
        job = scope.launch(ioDispatcher) {
            var scratch: File? = null
            try {
                val copied = try {
                    pick({ bytes ->
                        _state.value = ImportUiState.Copying(displayName, bytes)
                    }) { preview ->
                        currentCoroutineContext().ensureActive()
                        preview.onInvalidated = { _pdf.compareAndSet(preview, null) }
                        _pdf.value = preview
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
                    }
                    is IngestOutcome.Failed -> logPast(MAX_LISTED_ON_SCREEN, "detail", outcome.errors)
                    is IngestOutcome.Duplicate -> Unit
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
                _state.value = ImportUiState.Cancelled
                throw e
            } catch (e: Exception) {
                _state.value = ImportUiState.Failed(
                    displayName = displayName,
                    headline = "Import failed.",
                    details = listOf("$displayName: import failed (${e.message})")
                )
            } finally {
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
        _pdf.value?.invalidate()
        retryPick = null
        _state.value = ImportUiState.Idle
    }

    /** Cancels a running import when the ViewModel is finally dropped (not on rotation). */
    public override fun onCleared() {
        job?.cancel()
    }


    private fun deleteScratch(scratch: File?) {
        if (scratch == null) return
        try {
            scratch.delete()
        } catch (_: Exception) {
        }
    }
}
