package app.auloud.player

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import app.auloud.player.BuildConfig
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.data.RoomProgressRepository
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.ingest.PickedFile
import app.auloud.player.library.ImportScreen
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.ImportViewModel
import app.auloud.player.library.isActive
import app.auloud.player.library.LibraryScreen
import app.auloud.player.library.LibraryViewModel
import app.auloud.player.library.PrefsValidationStamps
import app.auloud.player.reader.BookScreen
import app.auloud.player.reader.ReaderPreviewScreen
import app.auloud.player.receive.ReceiveScreen
import app.auloud.player.receive.ReceiveViewModel
import app.auloud.player.render.JavaFileRenderIo
import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderStateStore
import app.auloud.player.render.StaleBookScan
import app.auloud.player.settings.SettingsScreen
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.FrameworkSafBackend
import app.auloud.player.storage.RoutingBundleStorage
import app.auloud.player.storage.SafBundleStorage
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.tts.bookVoiceVersionOf
import java.io.File

/** WP1 shell; WP5 wires the library screen. WP7 adds the player screen. */
class MainActivity : ComponentActivity() {

    // Registers its result launchers at construction, so it is built eagerly.
    private val folderAccess = FolderAccess(
        activity = this,
        notice = ::notice,
        rescan = { if (::libraryViewModel.isInitialized) libraryViewModel.rescan() },
        onPermissionResult = { granted ->
            if (::libraryViewModel.isInitialized) libraryViewModel.onPermissionResult(granted)
        }
    )

    // Routing storage shared by the ViewModel and the repositories: file
    // paths via FileBundleStorage, picked trees via SafBundleStorage.
    // `java.io.File` still never leaves the file branch.
    val routingStorage: BundleStorage by lazy {
        val appContext = applicationContext
        RoutingBundleStorage(FileBundleStorage()) { treeUri ->
            SafBundleStorage(
                treeUri,
                FrameworkSafBackend(appContext.contentResolver, treeUri)
            )
        }
    }

    // IN8: single repository graph shared by the library ViewModel and the
    // import driver (built once here so both see the same rows).
    private val database by lazy { AuloudDatabase.open(applicationContext) }
    private val libraryRepository: LibraryRepository by lazy {
        // Locals, not members: the import ViewModel outlives this activity.
        val db = database
        RoomLibraryRepository(
            db.bookDao(),
            routingStorage,
            progressDao = db.progressDao(),
            // FP2: book plus progress rows fall in one Room transaction.
            inTransaction = { block -> db.withTransaction { block() } }
        )
    }
    private val progressRepository: ProgressRepository by lazy {
        RoomProgressRepository(database.progressDao())
    }

    // IN8: import driver, a real ViewModel so a rotation keeps the import
    // running. The runner captures only the application context, the storage
    // and the repository (none of which reference this activity). The
    // picker hands a document URI; the copy lambda materializes it as a
    // cache file the importer owns and deletes afterwards.
    private val importViewModel: ImportViewModel by lazy {
        val appContext = applicationContext
        val storage = routingStorage
        val library = libraryRepository
        ViewModelProvider(this, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = ImportViewModel(
                runImport = { file, displayName, onProgress ->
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
            ) as T
        })[ImportViewModel::class.java]
    }

    // Slice 20 TR1: Wi-Fi receive driver (plain class, cleared in
    // onDestroy). The server lives only while the Receive screen is open;
    // a settled receive (import or duplicate) rescans so the library picks
    // the new row up. The duplicate rescan matters: a kill between the
    // folder move and the insert leaves a valid folder with no row, and
    // the rescan is what heals it.
    private val receiveVmDelegate = lazy {
        ReceiveViewModel(
            booksRoot = BooksRootResolver.defaultBooksRoot(applicationContext),
            cacheDir = applicationContext.cacheDir.absolutePath,
            storage = routingStorage,
            library = libraryRepository,
            onSettled = {
                if (::libraryViewModel.isInitialized) libraryViewModel.rescan()
            }
        )
    }
    private val receiveViewModel: ReceiveViewModel by receiveVmDelegate

    // IN8: system document picker for EPUBs (ACTION_OPEN_DOCUMENT needs no
    // new permission). A null URI is a picker cancel and stays silent.
    private val epubPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) {
            Log.i(TAG, "epub picker cancelled")
            return@registerForActivityResult
        }
        onEpubPicked(uri)
    }

    // WP5: single-activity graph built by hand (no navigation-compose in
    // Slice 1). The ViewModel survives config changes via ViewModelProvider;
    // row taps set `selectedBookId`, which WP7 builds the player screen on.
    private lateinit var libraryViewModel: LibraryViewModel

    /** Library notices channel (ViewModel may not exist yet at call time). */
    private fun notice(dir: String, reason: String) {
        if (::libraryViewModel.isInitialized) {
            libraryViewModel.addNotice(dir, reason)
        } else {
            Log.w(TAG, "notice before ViewModel ready: $dir: $reason")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        libraryViewModel = ViewModelProvider(
            this, LibraryFactory(applicationContext)
        )[LibraryViewModel::class.java]
        clearStaleImportScratch()
        folderAccess.onCreate()
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val state by libraryViewModel.uiState.collectAsState()
                        val importState by importViewModel.state.collectAsState()
                        // WP8: settings sits above the library/player switch and
                        // returns via Back. WP3/WP5 refinement: Settings also
                        // hosts the watch-folder list (add via picker, remove).
                        var showSettings by remember { mutableStateOf(false) }
                        // Slice 20 TR1: Receive screen above the library (below
                        // settings/import); leaving it stops the receiver.
                        var showReceive by remember { mutableStateOf(false) }
                        // RA0 throwaway: spike screen above everything, deleted
                        // with the spike once the RA0 decision is logged.
                        var showSpike by remember { mutableStateOf(false) }
                        // Hoisted activity state (see folderState): narrow reads
                        // keep recompositions cheap on the Tab E.
                        val watchFolders by folderAccess.folderState
                        // WP7: two-screen switch, no navigation library. A row tap
                        // sets selectedBookId (WP5 hook); the player screen takes
                        // over, back clears the selection. The service session
                        // survives the switch, so return reconnects to the spot.
                        val selectedBook = state.books.firstOrNull { it.id == state.selectedBookId }
                        // CP8: the spike screen is debug-only; the second conjunct
                        // is a constant false in release, so R8 drops the path.
                        // IN8: the import screen sits above everything while an
                        // import runs or its result is showing.
                        if (importState != ImportUiState.Idle) {
                            // Back never cancels silently: it is ignored while the
                            // import runs (the Cancel button is the explicit way out)
                            // and dismisses a finished result.
                            BackHandler { if (!importState.isActive) dismissImport() }
                            ImportScreen(
                                state = importState,
                                onCancel = importViewModel::cancel,
                                onDismiss = ::dismissImport
                            )
                        } else if (showSpike && BuildConfig.DEBUG) {
                            ReaderPreviewScreen(onBack = { showSpike = false })
                        } else if (showSettings) {
                            SettingsScreen(
                                onBack = { showSettings = false },
                                folders = watchFolders,
                                onAddFolder = folderAccess::launchFolderPicker,
                                onRemoveFolder = folderAccess::removeWatchFolder,
                                onOpenSpike = { showSpike = true }
                            )
                        } else if (showReceive) {
                            val receiveState by receiveViewModel.state.collectAsState()
                            ReceiveScreen(
                                state = receiveState,
                                onOpen = receiveViewModel::start,
                                onStop = receiveViewModel::stop,
                                onRetry = receiveViewModel::start,
                                onBack = {
                                    receiveViewModel.stop()
                                    showReceive = false
                                }
                            )
                        } else if (state.selectedBookId != null && selectedBook != null) {
                            // RA7: one book screen across all modes (Listen shows
                            // the Slice 1 player, Read/ReadListen the reader).
                            // IN9: unrendered books show the read-only screen
                            // (progress repo supplies the sid position).
                            // RN9: partial books show the render hub (panel plus
                            // per-chapter reader/player routing); renders and
                            // deletes rescan so the library chips follow.
                            BookScreen(
                                book = selectedBook,
                                storage = routingStorage,
                                onBack = libraryViewModel::clearSelection,
                                progress = progressRepository,
                                onBookChanged = libraryViewModel::rescan
                            )
                        } else {
                            LibraryScreen(
                                state = state,
                                onRescan = libraryViewModel::rescan,
                                onRetryPermission = libraryViewModel::onRetryPermission,
                                onBookSelected = libraryViewModel::onBookSelected,
                                onOpenSettings = {
                                    folderAccess.refreshFolderState()
                                    showSettings = true
                                },
                                onImportEpub = ::launchEpubPicker,
                                onReceiveWifi = { showReceive = true },
                                onDeleteBook = libraryViewModel::deleteBook
                            )
                        }
                    }
                }
            }
        }
    }

    /** Leftover scratch copies from a killed process go; a rotation's running import keeps its own. */
    private fun clearStaleImportScratch() {
        try {
            PickedFile.clearStale(cacheDir, importViewModel.state.value.isActive)
        } catch (e: Exception) {
            Log.w(TAG, "scratch cleanup failed: ${e.message}")
        }
    }

    /**
     * IN8: launches the system document picker (no permission needed; the
     * picked bytes are copied to cache by [copyUriToCache] and imported
     * from there). PDF1 adds the PDF type (on-device text extraction).
     */
    private fun launchEpubPicker() {
        try {
            epubPicker.launch(arrayOf("application/epub+zip", "application/pdf"))
        } catch (e: Exception) {
            Log.w(TAG, "epub picker unavailable: ${e.message}")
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
    private fun onEpubPicked(uri: Uri) {
        val displayName = displayNameFor(uri)
        val resolver = applicationContext.contentResolver
        val cache = applicationContext.cacheDir
        val started = importViewModel.startImport(displayName) {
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
    private fun dismissImport() {
        val succeeded = importViewModel.state.value as? ImportUiState.Succeeded
        importViewModel.reset()
        if (succeeded != null) {
            libraryViewModel.markValidated(succeeded.report.bundleDir)
            libraryViewModel.rescan()
        }
    }

    private fun displayNameFor(uri: Uri): String {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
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

    override fun onDestroy() {
        if (receiveVmDelegate.isInitialized()) receiveViewModel.clear()
        super.onDestroy()
    }

    /**
     * RN9: render job progress for one bundle dir (library chips).
     * Best effort and never throwing (a throw reads as no job): SAF
     * tokens have no `java.io.File` meaning, so they read as no job.
     */
    private fun readRenderJobProgress(bundleDir: String): RenderJobProgress? {        return try {
            val job = RenderStateStore.load(bundleDir, JavaFileRenderIo()).getOrNull()
                ?: return null
            val total = job.plan.orderedChapters.size
            if (total <= 0) return null
            RenderJobProgress(
                done = job.completedChapters.size,
                total = total,
                state = job.state
            )
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "AuloudMain"
    }

    /**
     * VS5: stale chapter count for one imported book (library chips).
     * Best effort and never throwing (null reads as no chip):
     * read-only books and books with nothing rendered scan as null, and
     * rendered chapter texts stream one at a time through the routing
     * storage (file and picked-folder books alike).
     */
    private fun readStaleCount(
        manifest: app.auloud.player.bundle.Manifest,
        bundleDir: String
    ): Int? {
        return try {
            val root = bundleDir.trimEnd('/')
            StaleBookScan.scan(
                manifest = manifest,
                readChapterText = { rel ->
                    try {
                        routingStorage.readText("$root/$rel")
                    } catch (_: Exception) {
                        null
                    }
                },
                globals = PrefsTtsStore.fromContext(applicationContext),
                versionOf = bookVoiceVersionOf(applicationContext)
            )?.summary?.stale
        } catch (_: Exception) {
            null
        }
    }

    /**
     * WP5: hand-written factory (no DI framework in Slice 1). Reuses the
     * activity-owned repository graph (IN8: shared with the import driver)
     * and wires the WP3 permission launcher into the ViewModel's retry
     * action.
     */
    private inner class LibraryFactory(
        private val appContext: Context
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val storage: BundleStorage = routingStorage
            return LibraryViewModel(
                storage = storage,
                watchFolderStore = folderAccess.watchFolderStore,
                libraryRepository = libraryRepository,
                progressRepository = progressRepository,
                isPermissionGranted = folderAccess::isPermissionGranted,
                requestPermission = folderAccess::requestPermission,
                // RN9: render job progress for the library chips
                // (`render-job.json` per book; best effort, never throws).
                renderJobReader = { bundleDir ->
                    readRenderJobProgress(bundleDir)
                },
                validationStamps = PrefsValidationStamps.fromContext(appContext, BuildConfig.VERSION_CODE),
                // VS5: stale chapter counts for the library chips
                // (`StaleBookScan` per book; best effort, never throws).
                staleReader = { manifest, bundleDir ->
                    readStaleCount(manifest, bundleDir)
                }
            ) as T
        }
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

