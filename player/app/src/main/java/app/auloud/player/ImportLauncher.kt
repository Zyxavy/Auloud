package app.auloud.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import app.auloud.player.data.LibraryRepository
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.ingest.PickedFile
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.ImportViewModel
import app.auloud.player.library.RunImport
import app.auloud.player.library.isActive
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.storage.BundleStorage
import java.io.File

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
    private val onImported: (bundleDir: String) -> Unit
) {

    private val viewModel: ImportViewModel by lazy {
        val runner = importRunner(activity.applicationContext, storage(), library())
        ViewModelProvider(activity, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ImportViewModel(runImport = runner) as T
        })[ImportViewModel::class.java]
    }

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
            PickedFile.clearStale(activity.cacheDir, viewModel.state.value.isActive)
        } catch (e: Exception) {
            Log.w(TAG, "scratch cleanup failed: ${e.message}")
        }
    }

    /**
     * IN8: launches the system document picker (no permission needed; the
     * picked bytes are copied to cache by [copyUriToCache] and imported
     * from there). PDF1 adds the PDF type (on-device text extraction).
     */
    fun launchPicker() {
        try {
            picker.launch(arrayOf("application/epub+zip", "application/pdf"))
        } catch (e: Exception) {
            Log.w(TAG, "document picker unavailable: ${e.message}")
            notice("Import", "The file picker is unavailable on this device.")
        }
    }

    /**
     * IN8: hands the picked document to the import driver. The display
     * name is best-effort (the picker label on the progress screen); the
     * copy lambda streams the document into a cache file the importer
     * owns. A second pick while an import runs is refused with a notice
     * instead of mixing two books into one progress screen.
     */
    private fun onPicked(uri: Uri) {
        val displayName = displayNameFor(uri)
        val resolver = activity.applicationContext.contentResolver
        val cache = activity.applicationContext.cacheDir
        val started = viewModel.startImport(displayName) {
            copyUriToCache(resolver, cache, uri, displayName)
        }
        if (!started) {
            Log.i(TAG, "import already running, picker result ignored")
            notice("Import", "An import is already running - please wait for it to finish.")
        }
    }

    /**
     * IN8: result-screen dismiss. A fresh import (and only that) triggers
     * a rescan so the new row plus its "Not rendered" chip appear;
     * duplicates, failures and cancels leave nothing behind and need
     * none. The scratch cache file is already deleted by the importer.
     */
    fun dismiss() {
        val succeeded = viewModel.state.value as? ImportUiState.Succeeded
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

/**
 * IN8: streams the picked document into a cache scratch file through
 * [PickedFile.copy]. Top level so the import job never captures the activity.
 */
private suspend fun copyUriToCache(resolver: ContentResolver, cacheDir: File, uri: Uri, displayName: String): File {
    val input = resolver.openInputStream(uri)
        ?: throw java.io.IOException("$displayName: picked document cannot be opened")
    return input.use {
        PickedFile.copy(
            input = it,
            mimeType = resolver.getType(uri),
            displayName = displayName,
            declaredSize = sizeFor(resolver, uri)
        ) { suffix -> File(cacheDir, "import-${System.currentTimeMillis()}$suffix") }
    }
}

private fun sizeFor(resolver: ContentResolver, uri: Uri): Long? = try {
    resolver.query(uri, null, null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else null
    }
} catch (e: Exception) {
    null
}
