package app.auloud.player

import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.saveable.rememberSaveable
import app.auloud.player.library.DocumentDetails
import app.auloud.player.library.LocalPdfCovers
import app.auloud.player.library.PdfCovers
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.room.withTransaction
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.data.RoomProgressRepository
import app.auloud.player.library.DocumentImportScreen
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.NowPlayingBar
import app.auloud.player.library.nowPlayingTarget
import app.auloud.player.library.NowPlayingState
import app.auloud.player.library.nowPlayingState
import app.auloud.player.library.rememberBarController
import app.auloud.player.playback.LoadedBookMonitor
import app.auloud.player.playback.PlaybackIntents
import app.auloud.player.library.isActive
import app.auloud.player.library.LibraryScreen
import app.auloud.player.library.LibraryFactory
import app.auloud.player.library.LibraryViewModel
import app.auloud.player.reader.BookScreen
import app.auloud.player.reader.ReaderMode
import app.auloud.player.reader.ReaderPreviewScreen
import app.auloud.player.reader.isListenAvailable
import app.auloud.player.receive.ReceiveOutcome
import app.auloud.player.receive.ReceiveScreen
import app.auloud.player.tts.SpeechSessions
import app.auloud.player.tts.supportsLocalNeural
import app.auloud.player.receive.ReceiveViewModel
import app.auloud.player.settings.FirstRunStore
import app.auloud.player.settings.PrefsFirstRunStore
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.settings.shouldShowFirstRun
import app.auloud.player.settings.PrefsThemeStore
import app.auloud.player.settings.SettingsScreen
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.FrameworkSafBackend
import app.auloud.player.storage.RoutingBundleStorage
import app.auloud.player.storage.SafBundleStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** WP1 shell; WP5 wires the library screen. WP7 adds the player screen. */
class MainActivity : ComponentActivity() {

    // Registers its result launchers at construction, so it is built eagerly.
    private val importLauncher = ImportLauncher(
        activity = this,
        storage = { routingStorage },
        library = { libraryRepository },
        progress = { progressRepository },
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
        val speechDir = cacheDir
        RoomLibraryRepository(
            db.bookDao(),
            routingStorage,
            progressDao = db.progressDao(),
            removeSpeech = { id ->
                if (BuildConfig.FLAVOR == "full") {
                    withContext(Dispatchers.IO) { SpeechSessions.inDirectory(speechDir).remove(id) }
                }
            },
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
            voicePacksEnabled = supportsLocalNeural(Build.SUPPORTED_ABIS.toList()),
            booksRoot = BooksRootResolver.defaultBooksRoot(applicationContext),
            cacheDir = applicationContext.cacheDir.absolutePath,
            storage = routingStorage,
            library = libraryRepository,
            onSettled = { outcome ->
                runOnUiThread {
                    if (outcome is ReceiveOutcome.Imported && outcome.updated &&
                        LoadedBookMonitor.bookId.value == outcome.bookId
                    ) {
                        val command = PlaybackIntents.bundleUpdated(this, outcome.bookId)
                        try {
                            startService(command)
                        } catch (_: IllegalStateException) {
                            stopService(command)
                        }
                    }
                    if (::libraryViewModel.isInitialized) libraryViewModel.rescan()
                }
            }
        )
    }
    private val receiveViewModel: ReceiveViewModel by receiveVmDelegate

    // WP5: the ViewModel survives config changes via ViewModelProvider; RD4
    // row taps navigate to the book route.
    private lateinit var libraryViewModel: LibraryViewModel
    private val themeStore by lazy { PrefsThemeStore.fromContext(applicationContext) }
    private val firstRunStore: FirstRunStore by lazy { PrefsFirstRunStore.fromContext(applicationContext) }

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
        if (savedInstanceState?.getBoolean("receiveStopped") == true) receiveViewModel.stop()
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
        // RD10: decide before the first frame so an updating user never sees Welcome.
        try {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (!shouldShowFirstRun(firstRunStore.isDone(), info.firstInstallTime, info.lastUpdateTime)) {
                firstRunStore.markDone()
            }
        } catch (_: Exception) {
            // Fall back to the scan-based rule below.
        }
        setContent {
            var themeMode by remember { mutableStateOf(themeStore.mode()) }
            AuloudTheme(mode = themeMode) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val covers = remember { PdfCovers(routingStorage) }
                    CompositionLocalProvider(LocalPdfCovers provides covers) {
                    Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        val state by libraryViewModel.uiState.collectAsState()
                        val importState by importLauncher.state.collectAsState()
                        // Hoisted activity state (see folderState): narrow reads
                        // keep recompositions cheap on the Tab E.
                        val watchFolders by folderAccess.folderState
                        // RD10a: existing installs (a library already scanned) skip first run.
                        var firstRunDone by remember { mutableStateOf(firstRunStore.isDone()) }
                        LaunchedEffect(state.books.isNotEmpty(), state.isScanning) {
                            if (!firstRunDone && state.books.isNotEmpty() && !state.isScanning) {
                                firstRunStore.markDone()
                                firstRunDone = true
                            }
                        }
                        if (!firstRunDone) {
                            FirstRunScreen(
                                onAddFolder = folderAccess::launchFolderPicker,
                                onDone = {
                                    firstRunStore.markDone()
                                    firstRunDone = true
                                }
                            )
                        } else {
                            // RD4: one NavHost replaces the old screen switch. Library
                            // taps navigate to book/{id}; the service session survives
                            // leaving a book, so return reconnects to the spot.
                            val navController = rememberNavController()
                            val backEntry by navController.currentBackStackEntryAsState()
                            val route = backEntry?.destination?.route ?: ROUTE_LIBRARY
                            val openBookId =
                                if (route == ROUTE_BOOK) backEntry?.arguments?.getString(ARG_BOOK_ID) else null
                            val loadedBookId by LoadedBookMonitor.bookId.collectAsState()
                            val nowPlayingId = nowPlayingTarget(loadedBookId, openBookId)
                            // Tab switches pop to the library; no state saving, the book
                            // screen reconnects to the service at the saved spot.
                            val goTab: (String) -> Unit = { target ->
                                if (target == ROUTE_SETTINGS) folderAccess.refreshFolderState()
                                navController.navigate(target) {
                                    popUpTo(ROUTE_LIBRARY)
                                    launchSingleTop = true
                                }
                            }
                            val tabs = listOf(
                                NavTab("Library", R.drawable.ic_menu_book, route == ROUTE_LIBRARY, true) {
                                    goTab(ROUTE_LIBRARY)
                                },
                                NavTab("Now playing", R.drawable.ic_headphones, route == ROUTE_BOOK, nowPlayingId != null) {
                                    if (openBookId == null && nowPlayingId != null) goTab(bookRoute(nowPlayingId))
                                },
                                NavTab("Settings", R.drawable.ic_settings, route == ROUTE_SETTINGS, true) {
                                    goTab(ROUTE_SETTINGS)
                                }
                            )
                            NavHost(
                                navController = navController,
                                startDestination = ROUTE_LIBRARY,
                                modifier = Modifier.fillMaxSize()
                            ) {
                                composable(ROUTE_LIBRARY) {
                                    var detailsId by rememberSaveable { mutableStateOf<String?>(null) }
                                    val details = state.books.firstOrNull { it.id == detailsId && !it.isMissing }
                                    if (details != null) {
                                        DocumentDetails(
                                            book = details,
                                            onBack = { detailsId = null },
                                            onRead = { navController.navigate(bookRoute(details.id, ReaderMode.Read)) },
                                            onListen = { navController.navigate(bookRoute(details.id, ReaderMode.Listen)) },
                                            onFavorite = { libraryViewModel.toggleFavorite(details.id) },
                                            onGenerate = { navController.navigate(generateAudioRoute(details.id)) }
                                        )
                                        return@composable
                                    }
                                    val readerModeStore = remember {
                                        PrefsReaderModeStore.fromContext(applicationContext)
                                    }
                                    // The bar connects only while a book is loaded.
                                    val barController = rememberBarController(loadedBookId)
                                    val barState = remember(barController) {
                                        barController?.state?.nowPlayingState()
                                    }
                                    val playback = barState?.collectAsState(NowPlayingState())?.value
                                    val loadedBook = state.books.firstOrNull { it.id == loadedBookId }
                                    LibraryNavigation(tabs) { openMenu ->
                                        Column(Modifier.fillMaxSize()) {
                                            if (importState == ImportUiState.Idle) {
                                                importLauncher.recentName?.let { name ->
                                                    app.auloud.player.ui.TextButton(onClick = importLauncher::resumePdf) {
                                                        androidx.compose.material3.Text("Resume PDF · $name", maxLines = 1)
                                                    }
                                                }
                                            }
                                            LibraryScreen(
                                                onOpenMenu = openMenu,
                                                state = state,
                                                onRescan = libraryViewModel::rescan,
                                                onRetryPermission = libraryViewModel::onRetryPermission,
                                                onBookSelected = {
                                                    detailsId = it
                                                },
                                                onContinueBook = { bookId, mode ->
                                                    navController.navigate(bookRoute(bookId, mode)) { launchSingleTop = true }
                                                },
                                                savedReaderMode = state.continueBook?.book?.let { recent ->
                                                    val fallback = if (isListenAvailable(recent.renderState)) {
                                                        readerModeStore.mode()
                                                    } else ReaderMode.Read
                                                    readerModeStore.bookMode(recent.id, fallback)
                                                } ?: ReaderMode.Read,
                                                onImportDocument = importLauncher::launchPicker,
                                                onReceiveWifi = {
                                                    navController.navigate(ROUTE_RECEIVE) { launchSingleTop = true }
                                                },
                                                onDeleteBook = libraryViewModel::deleteBook,
                                                onToggleFavorite = libraryViewModel::toggleFavorite,
                                                onSelectFilter = libraryViewModel::selectFilter,
                                                onGenerateBook = { id ->
                                                    navController.navigate(generateAudioRoute(id)) { launchSingleTop = true }
                                                },
                                                onAirBookId = if (playback?.isPlaying == true) loadedBookId else null,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (barController != null && playback != null &&
                                                playback.isConnected && loadedBook != null
                                            ) {
                                                NowPlayingBar(
                                                    book = loadedBook,
                                                    chapterTitle = playback.chapterTitle,
                                                    isPlaying = playback.isPlaying,
                                                    onOpen = { goTab(bookRoute(loadedBook.id)) },
                                                    onToggle = barController::playOrRestart
                                                )
                                            }
                                        }
                                    }
                                }
                                composable(ROUTE_BOOK) { entry ->
                                    val book = state.books.firstOrNull {
                                        it.id == entry.arguments?.getString(ARG_BOOK_ID)
                                    }
                                    if (book == null) {
                                        // Deleted or folder gone: back to the library
                                        // (not while a scan may still be listing it).
                                        LaunchedEffect(state.isScanning) {
                                            if (!state.isScanning) navController.popBackStack()
                                        }
                                    } else {
                                        // RA7: one book screen across all modes (Listen shows
                                        // the Slice 1 player, Read/ReadListen the reader).
                                        // IN9: unrendered books show the read-only screen
                                        // (progress repo supplies the sid position).
                                        // RN9: partial books show the render hub (panel plus
                                        // per-chapter reader/player routing); renders and
                                        // deletes rescan so the library chips follow.
                                        // System back leaves the book from the top screen; nested screens (chapter list,
                                        // hub reader, voices) register their own BackHandler later, which wins.
                                        BookScreen(
                                            book = book,
                                            storage = routingStorage,
                                            onBack = { navController.popBackStack() },
                                            progress = progressRepository,
                                            openGeneration = entry.arguments?.getString(ARG_CONTINUE_MODE) == GENERATE_AUDIO,
                                            continueMode = ReaderMode.entries.firstOrNull {
                                                it.name == entry.arguments?.getString(ARG_CONTINUE_MODE)
                                            },
                                            onBookChanged = libraryViewModel::rescan
                                        )
                                    }
                                }
                                composable(ROUTE_SETTINGS) {
                                    // WP8: settings (battery-optimization entry, voices,
                                    // themes). WP3/WP5 refinement: it also hosts the
                                    // watch-folder list (add via picker, remove).
                                    SettingsScreen(
                                        onBack = { navController.popBackStack() },
                                        folders = watchFolders,
                                        onAddFolder = folderAccess::launchFolderPicker,
                                        onRemoveFolder = folderAccess::removeWatchFolder,
                                        onOpenSpike = { navController.navigate(ROUTE_SPIKE) },
                                        onOpenReceive = { navController.navigate(ROUTE_RECEIVE) { launchSingleTop = true } },
                                        themeMode = themeMode,
                                        onThemeMode = {
                                            themeStore.setMode(it)
                                            themeMode = it
                                        }
                                    )
                                }
                                composable(ROUTE_RECEIVE) { entry ->
                                    DisposableEffect(entry) {
                                        val observer = LifecycleEventObserver { _, event ->
                                            when (event) {
                                                Lifecycle.Event.ON_RESUME -> receiveViewModel.resume()
                                                Lifecycle.Event.ON_PAUSE -> receiveViewModel.pause()
                                                else -> Unit
                                            }
                                        }
                                        entry.lifecycle.addObserver(observer)
                                        onDispose {
                                            entry.lifecycle.removeObserver(observer)
                                            receiveViewModel.pause()
                                        }
                                    }
                                    val receiveState by receiveViewModel.state.collectAsState()
                                    ReceiveScreen(
                                        state = receiveState,
                                        onStop = receiveViewModel::stop,
                                        onRetry = receiveViewModel::start,
                                        onBack = { navController.popBackStack() }
                                    )
                                }
                                // RA0 throwaway: spike screen, deleted with the spike once
                                // the RA0 decision is logged. CP8: debug-only; BuildConfig.DEBUG
                                // is a constant false in release, so R8 drops the route.
                                if (BuildConfig.DEBUG) {
                                    composable(ROUTE_SPIKE) {
                                        ReaderPreviewScreen(onBack = { navController.popBackStack() })
                                    }
                                }
                            }
                        }
                        // IN8: the import screen sits above everything while an
                        // import runs or its result is showing.
                        if (importState != ImportUiState.Idle) {
                            // Back never cancels silently: it is ignored while the
                            // import runs (the Cancel button is the explicit way out)
                            // and dismisses a finished result.
                            BackHandler { if (!importState.isActive) importLauncher.dismiss() }
                            // The pointerInput keeps touches from reaching the shell below.
                            Surface(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }) {
                                DocumentImportScreen(
                                    preview = importLauncher.pdf.collectAsState().value,
                                    onRetry = importLauncher::retry,
                                    onReselect = importLauncher::launchPicker,
                                    state = importState,
                                    onCancel = importLauncher::cancel,
                                    onDismiss = importLauncher::dismiss
                                )
                            }
                        }
                    }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (receiveVmDelegate.isInitialized()) {
            outState.putBoolean("receiveStopped", receiveViewModel.state.value.stopped)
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
