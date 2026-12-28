package app.auloud.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.ingest.PickedFile
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.ImportViewModel
import app.auloud.player.library.PDF_VIEWPORTS_PREFS
import app.auloud.player.library.PREVIEW_VIEWPORT_PREFIX
import app.auloud.player.library.PdfBookHandoff
import app.auloud.player.library.PdfBookHandoffResult
import app.auloud.player.library.PdfHandoffRequest
import app.auloud.player.library.PdfImportHandoff
import app.auloud.player.library.RECENT_PDF_PREFS
import app.auloud.player.library.RunImport
import app.auloud.player.library.clearRecentPreviewIfSession
import app.auloud.player.library.isActive
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PrefsPdfSpeechResumeStore
import app.auloud.player.reader.OriginalPdfSource
import app.auloud.player.reader.PdfSelection
import app.auloud.player.reader.extractPdfGlyphs
import app.auloud.player.reader.migratePdfMarks
import app.auloud.player.reader.stagedPdfGlyphs
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.PickedDocument
import app.auloud.player.storage.openPdfPages

/**
 * Import picker, display-name lookup, picked-file copy and stale scratch sweep,
 * moved out of [MainActivity]. Built during the activity's field
 * initialisation (the picker must be registered before STARTED), so storage
 * and library come in as providers and are read only when an import starts.
 *
 * IN8: the import driver is a real ViewModel so a rotation keeps the import
 * running. Nothing it captures references the activity: [importRunner] sees
 * only the application context, the storage and the repository.
 */
class ImportLauncher(
    private val activity: ComponentActivity,
    private val storage: () -> BundleStorage,
    private val library: () -> LibraryRepository,
    private val notice: (dir: String, reason: String) -> Unit,
    /** Called with the new bundle dir when a fresh import's result screen is dismissed. */
    private val onImported: (bundleDir: String) -> Unit,
    /** Optional provider for [ProgressRepository] so PDF preview speech hands off into book progress. */
    private val progress: (() -> ProgressRepository)? = null
) {

    private val viewModel: ImportViewModel by lazy {
        val appContext = activity.applicationContext
        val bundleStorage = storage()
        val libraryRepo = library()
        val progressRepo = progress?.invoke()
        val runner = importRunner(appContext, bundleStorage, libraryRepo)
        val handoff = pdfHandoffRunner(appContext, bundleStorage, libraryRepo, progressRepo)
        ViewModelProvider(activity, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ImportViewModel(runImport = runner, onPdfHandoff = handoff) as T
        })[ImportViewModel::class.java]
    }

    private val documents by lazy {
        PickedDocument(activity.applicationContext, previewInUse = ::isAnyPreviewSpeechActive)
    }
    internal val pdf get() = viewModel.pdf
    internal val recentName get() = documents.recentName
    internal fun resumePdf() {
        documents.recentUri?.let { uri ->
            val name = recentName ?: "PDF"
            viewModel.startPicked(name, documents.pick(uri, name, resume = true))
        }
    }
    internal fun retry() { viewModel.retry() }

    val state get() = viewModel.state

    fun cancel() = viewModel.cancel()

    // IN8: system document picker for EPUBs (ACTION_OPEN_DOCUMENT needs no
    // new permission). A null URI is a picker cancel and stays silent.
    private val picker = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) {
            Log.i(TAG, "epub picker cancelled")
            return@registerForActivityResult
        }
        onPicked(uri)
    }

    /** Leftover scratch copies from a killed process go; a rotation's running import keeps its own. */
    fun clearStaleScratch() {
        try {
            if (viewModel.state.value == ImportUiState.Idle && !isAnyPreviewSpeechActive()) {
                documents.clearStale()
            }
            PickedFile.clearStale(activity.cacheDir, viewModel.state.value.isActive)
        } catch (e: Exception) {
            Log.w(TAG, "scratch cleanup failed: ${e.message}")
        }
    }

    fun launchPicker() {
        try {
            picker.launch(arrayOf("application/epub+zip", "application/pdf"))
        } catch (e: Exception) {
            Log.w(TAG, "document picker unavailable: ${e.message}")
            notice("Import", "The file picker is unavailable on this device.")
        }
    }

    private fun onPicked(uri: Uri) {
        val displayName = displayNameFor(uri)
        val started = viewModel.startPicked(displayName, documents.pick(uri, displayName, resume = false))
        if (!started) {
            Log.i(TAG, "import already running, picker result ignored")
            notice("Import", "An import is already running - please wait for it to finish.")
        }
    }

    /**
     * IN8/PDF7: result-screen dismiss. Calling [ImportViewModel.reset] runs a
     * final PDF preview handoff pass for both fresh imports and verified
     * duplicates (without stopping live speech) and clears durable recent
     * preview state when verified. Only a fresh import triggers a library
     * rescan; duplicates, failures and cancels need none.
     */
    fun dismiss() {
        val succeeded = viewModel.state.value as? ImportUiState.Succeeded
        viewModel.verifiedPendingSessionRawId()?.let { rawSessionId ->
            clearRecentPreviewIfSession(
                activity.applicationContext.getSharedPreferences(RECENT_PDF_PREFS, Context.MODE_PRIVATE),
                rawSessionId
            )
        }
        viewModel.reset()
        if (succeeded != null) onImported(succeeded.report.bundleDir)
    }

    private fun displayNameFor(uri: Uri): String {
        return try {
            activity.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) {
                    cursor.getString(index)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } ?: "book"
        } catch (e: Exception) {
            Log.w(TAG, "display name unreadable: ${e.message}")
            "book"
        }
    }

    private companion object {
        const val TAG = "AuloudMain"
    }
}

private fun isAnyPreviewSpeechActive(): Boolean =
    PdfSpeechBridge.state.value?.let {
        it.id.startsWith(PREVIEW_VIEWPORT_PREFIX) && it.error == null
    } == true

private fun isPreviewSpeechActive(sessionId: String): Boolean =
    PdfSpeechBridge.state.value?.let {
        it.id == sessionId && it.error == null
    } == true

/**
 * Top level so the returned lambda captures only the application context, the
 * storage and the repositories, never the activity.
 */
private fun pdfHandoffRunner(
    appContext: Context,
    storage: BundleStorage,
    library: LibraryRepository,
    progress: ProgressRepository?
): PdfImportHandoff {
    val viewportPrefs = appContext.getSharedPreferences(PDF_VIEWPORTS_PREFS, Context.MODE_PRIVATE)
    val recentPrefs = appContext.getSharedPreferences(RECENT_PDF_PREFS, Context.MODE_PRIVATE)
    val speechStore = PrefsPdfSpeechResumeStore.fromContext(appContext)
    val handoff = PdfBookHandoff(
        storage = storage,
        library = library,
        progress = progress,
        viewportPrefs = viewportPrefs,
        recentPrefs = recentPrefs,
        speechResumeStore = speechStore
    )
    return { event ->
        val speechActive = isPreviewSpeechActive(event.previewSessionId)
        val clearPreviewSession = event.isDismiss && !speechActive
        val result = handoff.handoff(
            request = PdfHandoffRequest(
                bookId = event.bookId,
                bundleDir = event.bundleDir,
                previewSessionId = event.previewSessionId,
                previewPage = event.previewPage,
                openPreviewSource = {
                    event.sourceFile.takeIf { it.isFile }?.let { file ->
                        runCatching { file.inputStream() }.getOrNull()
                    }
                },
                speechUpdatedAtMs = event.speechUpdatedAtMs,
                isDuplicate = event.isDuplicate,
                clearRecentOnSuccess = true,
                clearPreviewSessionOnSuccess = clearPreviewSession,
                readPageCount = { bundleSourcePath ->
                    val renderer = openPdfPages(appContext, storage, bundleSourcePath)
                    try {
                        renderer.pageCount
                    } finally {
                        renderer.close()
                    }
                },
                extractSelection = { bundleSourcePath, page ->
                    val glyphs = if (event.sourceFile.isFile) {
                        stagedPdfGlyphs(appContext, event.sourceFile, page)
                    } else {
                        extractPdfGlyphs(appContext, OriginalPdfSource(storage, bundleSourcePath), page)
                    }
                    PdfSelection(glyphs)
                }
            ),
            sessionState = event.sessionState
        )
        if (event.isDismiss && !event.afterSpeech && result is PdfBookHandoffResult.Applied) {
            migratePdfMarks(appContext, event.previewSessionId, result.viewportId)
        }
        if (event.isDismiss && result is PdfBookHandoffResult.Applied && !isPreviewSpeechActive(event.previewSessionId)) {
            PdfSpeechBridge.clearResume(event.previewSessionId)
            if (!event.afterSpeech && !isAnyPreviewSpeechActive()) {
                try {
                    PickedDocument(appContext).clearStale()
                } catch (e: Exception) {
                    Log.w("AuloudMain", "post-handoff preview cleanup failed: ${e.message}")
                }
            }
        }
    }
}

/**
 * Top level so the returned lambda captures only the application context, the
 * storage and the repository, never the activity.
 */
private fun importRunner(
    appContext: Context,
    storage: BundleStorage,
    library: LibraryRepository
): RunImport = { file, displayName, onProgress ->
    val booksRoot = BooksRootResolver.defaultBooksRoot(appContext)
    if (file.extension.lowercase() == "pdf") {
        IngestPipeline.importPdf(
            pdfFile = file,
            displayName = displayName,
            booksRoot = booksRoot,
            storage = storage,
            library = library,
            onProgress = onProgress,
            onPrepareProgress = onProgress,
            appContext = appContext
        )
    } else {
        IngestPipeline.importEpub(
            epubFile = file,
            displayName = displayName,
            booksRoot = booksRoot,
            storage = storage,
            library = library,
            onProgress = onProgress,
            onPrepareProgress = onProgress
        )
    }
}
