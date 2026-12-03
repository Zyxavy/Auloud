package app.auloud.player

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.data.RoomProgressRepository
import app.auloud.player.library.ImportScreen
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.isActive
import app.auloud.player.library.LibraryScreen
import app.auloud.player.library.LibraryFactory
import app.auloud.player.library.LibraryViewModel
import app.auloud.player.reader.BookScreen
import app.auloud.player.reader.ReaderPreviewScreen
import app.auloud.player.receive.ReceiveScreen
import app.auloud.player.receive.ReceiveViewModel
import app.auloud.player.settings.PrefsThemeStore
import app.auloud.player.settings.SettingsScreen
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.FrameworkSafBackend
import app.auloud.player.storage.RoutingBundleStorage
import app.auloud.player.storage.SafBundleStorage

/** WP1 shell; WP5 wires the library screen. WP7 adds the player screen. */
class MainActivity : ComponentActivity() {

    // Registers its result launchers at construction, so it is built eagerly.
    private val importLauncher = ImportLauncher(
        activity = this,
        storage = { routingStorage },
        library = { libraryRepository },
        notice = ::notice,
        onImported = { bundleDir ->
            libraryViewModel.markValidated(bundleDir)
            libraryViewModel.rescan()
        }
    )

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

    // WP5: single-activity graph built by hand (no navigation-compose in
    // Slice 1). The ViewModel survives config changes via ViewModelProvider;
    // row taps set `selectedBookId`, which WP7 builds the player screen on.
    private lateinit var libraryViewModel: LibraryViewModel
    private val themeStore by lazy { PrefsThemeStore.fromContext(applicationContext) }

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
            this,
            LibraryFactory(
                appContext = applicationContext,
                storage = routingStorage,
                watchFolderStore = folderAccess.watchFolderStore,
                libraryRepository = libraryRepository,
                progressRepository = progressRepository,
                isPermissionGranted = folderAccess::isPermissionGranted,
                requestPermission = folderAccess::requestPermission
            )
        )[LibraryViewModel::class.java]
        importLauncher.clearStaleScratch()
        folderAccess.onCreate()
        setContent {
            var themeMode by remember { mutableStateOf(themeStore.mode()) }
            AuloudTheme(mode = themeMode) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val state by libraryViewModel.uiState.collectAsState()
                        val importState by importLauncher.state.collectAsState()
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
                            BackHandler { if (!importState.isActive) importLauncher.dismiss() }
                            ImportScreen(
                                state = importState,
                                onCancel = importLauncher::cancel,
                                onDismiss = importLauncher::dismiss
                            )
                        } else if (showSpike && BuildConfig.DEBUG) {
                            BackHandler { showSpike = false }
                            ReaderPreviewScreen(onBack = { showSpike = false })
                        } else if (showSettings) {
                            BackHandler { showSettings = false }
                            SettingsScreen(
                                onBack = { showSettings = false },
                                folders = watchFolders,
                                onAddFolder = folderAccess::launchFolderPicker,
                                onRemoveFolder = folderAccess::removeWatchFolder,
                                onOpenSpike = { showSpike = true },
                                themeMode = themeMode,
                                onThemeMode = {
                                    themeStore.setMode(it)
                                    themeMode = it
                                }
                            )
                        } else if (showReceive) {
                            val closeReceive = {
                                receiveViewModel.stop()
                                showReceive = false
                            }
                            BackHandler(onBack = closeReceive)
                            val receiveState by receiveViewModel.state.collectAsState()
                            ReceiveScreen(
                                state = receiveState,
                                onOpen = receiveViewModel::start,
                                onStop = receiveViewModel::stop,
                                onRetry = receiveViewModel::start,
                                onBack = closeReceive
                            )
                        } else if (state.selectedBookId != null && selectedBook != null) {
                            // RA7: one book screen across all modes (Listen shows
                            // the Slice 1 player, Read/ReadListen the reader).
                            // IN9: unrendered books show the read-only screen
                            // (progress repo supplies the sid position).
                            // RN9: partial books show the render hub (panel plus
                            // per-chapter reader/player routing); renders and
                            // deletes rescan so the library chips follow.
                            // System back leaves the book from the top screen; nested screens (chapter list,
                            // hub reader, voices) register their own BackHandler later, which wins.
                            BackHandler { libraryViewModel.clearSelection() }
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
                                onImportEpub = importLauncher::launchPicker,
                                onReceiveWifi = { showReceive = true },
                                onDeleteBook = libraryViewModel::deleteBook
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (receiveVmDelegate.isInitialized()) receiveViewModel.clear()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AuloudMain"
    }
}
