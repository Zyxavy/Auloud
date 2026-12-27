package app.auloud.player.reader

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import app.auloud.player.ui.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import app.auloud.player.ui.OutlinedButton
import androidx.compose.material3.Text
import app.auloud.player.ui.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.auloud.player.BuildConfig
import app.auloud.player.R
import app.auloud.player.data.ProgressRepository
import app.auloud.player.library.BookUiModel
import app.auloud.player.playback.PlayerCover
import app.auloud.player.playback.PlayerScreen
import app.auloud.player.render.ChapterOpenTarget
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.render.ChapterRenderState
import app.auloud.player.render.ChapterStaleState
import app.auloud.player.render.JavaFileRenderIo
import app.auloud.player.render.RenderDebugOverlay
import app.auloud.player.render.RenderJobState
import app.auloud.player.render.RenderPanel
import app.auloud.player.render.RenderPanelViewModel
import app.auloud.player.render.RenderService
import app.auloud.player.render.RenderServicePolicy
import app.auloud.player.render.bannerFor
import app.auloud.player.render.buildChapterMediaMap
import app.auloud.player.render.listenChapterTarget
import app.auloud.player.render.listenEntryIsLive
import app.auloud.player.render.partialChapterTarget
import app.auloud.player.render.rerenderModeName
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.settings.isRenderDebugAvailable
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.tts.bookVoiceVersionOf
import app.auloud.player.tts.buildEngineRegistry
import app.auloud.player.tts.releaseOffMain
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * RN9: hub for partially rendered (2.0 `partial`) books (Slice 10).
 *
 * A partial book is neither fully playable nor read-only: rendered
 * chapters listen, unrendered chapters read. This screen owns the
 * [RenderPanelViewModel] (render panel: estimate, options, voices,
 * start, delete) plus a chapter list with per-chapter
 * states and actions. Tapping a chapter saves the position, then opens
 * the right screen: rendered chapters listen in [PlayerScreen] (the RN8
 * sparse playlist starts through the chapter map, and the
 * end-of-rendered-portion message surfaces through its notice line),
 * unrendered chapters read in [UnrenderedBookScreen]. Back always
 * returns here, so Listen is never a dead end.
 *
 * [chapters] arrives from [BookScreen] (null = not loaded yet).
 *
 * VS4: the "Choose voices" panel link plus the hub "Voices" button open
 * the book-scoped voice screen ([BookVoiceScreen]) hosted here, not the
 * global Settings screen. The old Settings landing (panel to hub to book
 * to MainActivity to Settings) is removed: this book's voices live in
 * the manifest, globals stay in Settings.
 *
 * API 24 safe: Compose + coroutines only (service contact is plain
 * `startService`, the API 24 entry the render service documents).
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun PartialBookScreen(
    book: BookUiModel,
    storage: BundleStorage,
    progress: ProgressRepository,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    chapters: List<ChapterEntry>? = null,
    /**
     * OPEN1: chapter-list failure from [BookScreen] (load timed out).
     * Shown with a retry instead of the eternal spinner.
     */
    loadingError: String? = null,
    /** OPEN5: chapter-load run counters for the gate diagnostic. */
    loadSignals: LoadSignals = LoadSignals(),
    onRetryLoading: () -> Unit = {},
    continueMode: ReaderMode? = null,
    openGeneration: Boolean = false,
    onBookChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val started = remember(book.id) { android.os.SystemClock.uptimeMillis() }
    val panelEngines = remember(book.id) {
        buildEngineRegistry(appContext, File(appContext.cacheDir, "panel-tts-probe"))
    }
    val panelVm = remember(book.id) {
        RenderPanelViewModel(
            bookId = book.id,
            bundleDir = book.bundleDir,
            storage = storage,
            progress = progress,
            voices = PrefsTtsStore.fromContext(appContext),
            fileIo = JavaFileRenderIo(),
            onStartRender = { chapter, scopeName, nextN ->
                try {
                    appContext.startService(
                        RenderService.startIntent(appContext, book.id, chapter, scopeName, nextN)
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "render start failed: ${e.message}")
                }
            },
            onPauseRender = { sendRenderAction(appContext, RenderService.ACTION_PAUSE) },
            onResumeRender = { sendRenderAction(appContext, RenderService.ACTION_RESUME) },
            onCancelRender = { sendRenderAction(appContext, RenderService.ACTION_CANCEL) },
            onBookChanged = onBookChanged,
            versionOf = bookVoiceVersionOf(appContext),
            onStartRerender = { chapter, mode ->
                try {
                    appContext.startService(
                        RenderService.startRerenderIntent(
                            appContext,
                            book.id,
                            chapter,
                            rerenderModeName(mode)
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "re-render start failed: ${e.message}")
                }
            },
            registry = panelEngines.registry,
            freeBytes = {
                try {
                    File(book.bundleDir).usableSpace
                } catch (_: Exception) {
                    0L
                }
            }
        ).also {
            Log.d(TAG, "open engines+panel took ${android.os.SystemClock.uptimeMillis() - started}ms")
        }
    }
    DisposableEffect(book.id) {
        onDispose {
            panelVm.clear()
            releaseOffMain { panelEngines.release() }
        }
    }
    val panelState by panelVm.state.collectAsState()
    val map = remember(panelState.manifest) {
        panelState.manifest?.let(::buildChapterMediaMap)
    }
    // Loading stopwatch: the phase line below carries live seconds, so a
    // stuck open names both where it waits and for how long (climbing
    // seconds means Main is free and a background load is stuck; a
    // frozen number means Main itself is blocked).
    val hubLoading = chapters == null || map == null
    var loadingSecs by remember(book.id) { mutableIntStateOf(0) }
    LaunchedEffect(book.id, hubLoading) {
        loadingSecs = 0
        while (hubLoading) {
            delay(1_000L)
            loadingSecs++
        }
    }
    var listenAt by rememberSaveable(book.id) { mutableStateOf<Int?>(null) }
    var readAt by rememberSaveable(book.id) { mutableStateOf<Int?>(null) }
    var showMakeAudio by rememberSaveable(book.id) { mutableStateOf(openGeneration) }
    // RD5d: unrendered books open the landing page; the reader opens from Read or Listen now.
    // ST7-fix: "Listen now" opens the reader already playing the stream.
    var readAutoPlay by remember(book.id) { mutableStateOf(false) }
    var showChapters by remember(book.id) { mutableStateOf(false) }
    var showBookVoices by remember(book.id) { mutableStateOf(false) }
    var pendingDelete by remember(book.id) { mutableStateOf<Int?>(null) }
    // VS5: bulk delete-stale-audio confirm (the per-chapter confirm
    // above stays untouched).
    var pendingDeleteStale by remember(book.id) { mutableStateOf(false) }

    // Consume the navigation request once. Restoring a reader must not replay a Listen tap.
    var pendingContinue by rememberSaveable(book.id) { mutableStateOf(continueMode) }
    LaunchedEffect(map, chapters, pendingContinue) {
        val chapterMap = map ?: return@LaunchedEffect
        val mode = pendingContinue ?: return@LaunchedEffect
        if (chapters.isNullOrEmpty()) return@LaunchedEffect
        val position = panelState.readingChapter
        if (mode == ReaderMode.Listen && partialChapterTarget(position, chapterMap) == ChapterOpenTarget.LISTEN) {
            listenAt = position
        } else {
            readAutoPlay = mode == ReaderMode.Listen
            readAt = position
        }
        pendingContinue = null
    }

    fun openChapter(pos: Int, autoplay: Boolean = false) {
        val target = map?.let { partialChapterTarget(pos, it) } ?: return
        if (target == ChapterOpenTarget.READ && !autoplay) {
            PrefsReaderModeStore.fromContext(appContext).rememberBookMode(book.id, ReaderMode.Read)
        }
        readAutoPlay = autoplay
        scope.launch(Dispatchers.IO) {
            try {
                progress.save(book.id, pos, 0L)
            } catch (_: Exception) {
            }
            withContext(Dispatchers.Main) {
                when (target) {
                    ChapterOpenTarget.LISTEN -> listenAt = pos
                    ChapterOpenTarget.READ -> readAt = pos
                }
            }
        }
    }

    fun openSearchPlayback(position: Int, rendered: Boolean) {
        readAutoPlay = false
        listenAt = position.takeIf { rendered }
        readAt = position.takeUnless { rendered }
    }

    if (listenAt != null) {
        PlayerScreen(
            book = book,
            onBack = {
                listenAt = null
                panelVm.refresh()
            },
            modifier = modifier,
            chapters = remember(panelState.manifest, map) {
                renderedMediaEntries(panelState)
            },
            showChapters = showChapters,
            onOpenChapters = { showChapters = true },
            onDismissChapters = { showChapters = false },
            extraActions = { FindInBookAction(book, storage, onPlay = ::openSearchPlayback) }
        )
        return
    }
    if (readAt != null) {
        val closeReader = {
            readAt = null
            readAutoPlay = false
            panelVm.refresh()
        }
        // System Back runs the on-screen Back lambda (the chapter list inside registers deeper and wins).
        BackHandler(onBack = closeReader)
        UnrenderedBookScreen(
            book = book,
            storage = storage,
            progress = progress,
            onBack = closeReader,
            modifier = modifier,
            // OPEN6: the reader's gate waits on this list; dropping it made
            // every imported book wait forever on a load nobody started.
            chapters = chapters,
            loadSignals = loadSignals,
            onRetryLoading = onRetryLoading,
            showChapters = showChapters,
            onOpenChapters = { showChapters = true },
            onDismissChapters = { showChapters = false },
            onOpenRender = closeReader,
            autoPlayChapter = readAt?.takeIf { readAutoPlay },
            onSearchPlay = ::openSearchPlayback
        )
        return
    }
    if (showBookVoices) {
        BookVoiceHost(
            book = book,
            storage = storage,
            progress = progress,
            onBack = {
                showBookVoices = false
                panelVm.refresh()
            },
            onBookChanged = {
                panelVm.refresh()
                onBookChanged()
            },
            modifier = modifier
        )
        return
    }
    val entries = chapters
    // An empty list WITH a load error is still a loading failure (the
    // timeout reports emptyList, never null); without this the gate
    // below would open an empty hub with no explanation.
    if (entries == null || map == null || (entries.isEmpty() && loadingError != null)) {
        // OPEN1: either gate may now carry a named failure (chapter-list
        // timeout from the host, panel manifest error from its own load).
        // A named failure shows text plus a way forward; only a clean
        // load with neither gate ready keeps the spinner.
        // The error shows whenever the list is missing OR came back
        // empty from a failed load (timeout reports emptyList, never
        // null, so a null check alone would swallow it).
        val chapterGateError = if (entries.isNullOrEmpty()) loadingError else null
        val panelGateError = if (entries != null && map == null) {
            panelState.manifestError
        } else {
            null
        }
        val gateError = chapterGateError ?: panelGateError
        // OPEN5: a gate with no error must not sit unexplained. Past
        // [STUCK_AFTER_SECS] the card names every part still waiting. The
        // seconds clock only ticks while Main is free, so even a dead
        // loader (the one thing a load-side guard cannot report) ends up
        // on screen as counters that never moved.
        val gateText = gateError ?: stuckWaitText(
            loadingSecs,
            listOf(
                when {
                    entries == null ->
                        "chapter list: still waiting (${loadSignalText(loadSignals)}; no error)"
                    entries.isEmpty() -> "chapter list: empty (${loadSignalText(loadSignals)})"
                    else -> "chapter list: ready (${entries.size} chapters)"
                },
                when {
                    map != null -> "render panel: ready"
                    panelState.isLoading -> "render panel: still loading (no error yet)"
                    else -> "render panel: not loading, no manifest and no error"
                },
                "folder: ${book.bundleDir}"
            )
        )
        if (gateText != null) {
            GateCard(
                message = gateText,
                onRetry = {
                    onRetryLoading()
                    panelVm.refresh()
                },
                onBack = onBack,
                modifier = modifier
            )
            return
        }
        ReaderScreen(
            state = ReaderState(isTextLoading = true),
            onBack = onBack,
            modifier = modifier,
            loadingText = if (entries == null) {
                "Loading book… ${loadingSecs}s"
            } else {
                "Preparing… ${loadingSecs}s"
            }
        )
        return
    }
    if (showChapters) {
        // VS5: stale actions ride the panel state (badges for every
        // chapter, re-render only on file books with editable voices;
        // the hub keeps its own Voices button, so no header Voices here).
        val staleSummary = panelState.staleSummary
        val staleActions = panelState.isFileBook && !panelState.staleReadOnly &&
            staleSummary != null
        val staleCount = staleSummary?.stale ?: 0
        ChapterListScreen(
            entries = entries,
            currentIndex = panelState.readingChapter,
            onJump = {
                showChapters = false
                openChapter(it)
            },
            onBack = { showChapters = false },
            modifier = modifier,
            renderStateOf = { pos ->
                panelState.chapterStates[pos] ?: ChapterRenderState.UNRENDERED
            },
            markerListeningOf = { pos ->
                // Unrendered chapters stream, so a known map lists every chapter.
                map != null || pos in panelState.renderedPositions
            },
            onRenderChapter = panelVm::renderChapter,
            onDeleteChapterAudio = { pendingDelete = it },
            staleStateOf = if (staleSummary != null) {
                { pos -> panelState.staleStates[pos] ?: ChapterStaleState.NOT_RENDERED }
            } else {
                null
            },
            staleBannerText = staleSummary?.let(::bannerFor)?.text,
            staleCount = staleCount,
            onRerenderStale = if (staleActions) {
                { _ -> panelVm.rerenderStale() }
            } else {
                null
            },
            onRerenderChapter = if (staleActions) {
                panelVm::rerenderChapterStale
            } else {
                null
            },
            onDeleteStaleAudio = if (staleActions && staleCount > 0) {
                { pendingDeleteStale = true }
            } else {
                null
            },
            onOpenVoices = null,
            onPlayChapter = {
                showChapters = false
                openChapter(it, autoplay = true)
            }
        )
    } else {
        // UX1: prominent Listen entry (saved-rendered chapter, else
        // first rendered); disabled while nothing is rendered. ST5: with
        // streaming it targets the reading chapter ("Listen now").
        val listenTarget = remember(panelState.renderedPositions, panelState.readingChapter, map) {
            map?.let {
                listenChapterTarget(panelState.renderedPositions, panelState.readingChapter)
            }
        }
        val listenLive = listenEntryIsLive(listenTarget, panelState.renderedPositions)
        Column(modifier = modifier.fillMaxSize()) {
            AuloudTopAppBar(
                title = panelState.title.ifBlank { book.title },
                onBack = onBack,
                actions = {
                    FindInBookAction(book, storage, onPlay = ::openSearchPlayback)
                    AppBarAction(R.drawable.ic_format_list_bulleted, "Chapters", { showChapters = true })
                }
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PlayerCover(book)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(book.title, style = MaterialTheme.typography.headlineSmall)
                        Text(book.author ?: "Unknown author", style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(
                        onClick = { listenTarget?.let { openChapter(it, autoplay = listenLive) } },
                        enabled = listenTarget != null,
                        modifier = Modifier.fillMaxWidth().height(56.dp)
                    ) { Text(if (listenLive) "Listen now" else "Listen") }
                    OutlinedButton(
                        onClick = {
                            if (entries.isNotEmpty()) {
                                PrefsReaderModeStore.fromContext(appContext).rememberBookMode(book.id, ReaderMode.Read)
                                readAutoPlay = false
                                readAt = panelState.readingChapter.coerceIn(0, entries.size - 1)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Read") }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { showMakeAudio = true },
                            modifier = Modifier.weight(1f)
                        ) { Text("Make audiobook") }
                        OutlinedButton(
                            onClick = { showBookVoices = true },
                            modifier = Modifier.weight(1f)
                        ) { Text("Voices") }
                    }
                    // Progress without opening the sheet (the panel state has no ready-made text).
                    when (panelState.jobState) {
                        RenderJobState.RUNNING, RenderJobState.QUEUED ->
                            Text("Making audio...", style = MaterialTheme.typography.bodyMedium)
                        else -> Unit
                    }
                }
                if (isRenderDebugAvailable(BuildConfig.DEBUG)) {
                    Spacer(Modifier.height(8.dp))
                    RenderDebugSection(
                        bookId = book.id,
                        panelVm = panelVm,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
        }
        if (showMakeAudio) {
            ModalBottomSheet(
                onDismissRequest = { showMakeAudio = false },
                shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
            ) {
                // Estimate word counts fill only while the panel shows: book
                // open (reader-first) never pays for them, and every manifest
                // reload refires the effect for a fresh fill.
                LaunchedEffect(map, panelState.isLoading) {
                    if (!panelState.isLoading) panelVm.ensureWordCounts()
                }
                Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    RenderPanel(
                        state = panelState,
                        onSelectOption = panelVm::selectOption,
                        onSetNextN = panelVm::setNextN,
                        onStart = panelVm::start,
                        onPause = panelVm::pause,
                        onResume = panelVm::resume,
                        onCancel = panelVm::cancel,
                        onDeleteAllAudio = panelVm::deleteAllAudio,
                        onOpenVoiceSettings = { showMakeAudio = false; showBookVoices = true },
                        onDismissError = panelVm::dismissError
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
    pendingDelete?.let { pos ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            confirmButton = {
                OutlinedButton(
                    onClick = {
                        pendingDelete = null
                        panelVm.deleteChapterByPos(pos)
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingDelete = null }) { Text("Keep") }
            },
            title = { Text("Delete this chapter's audio?") },
            text = { Text("The chapter goes back to having no audio. This cannot be undone.") }
        )
    }
    // VS5: bulk delete-stale-audio confirm. Stale audio is the current
    // playable audio, so every stale chapter returns to unrendered and
    // the next render recreates it with the current voices.
    if (pendingDeleteStale) {
        AlertDialog(
            onDismissRequest = { pendingDeleteStale = false },
            confirmButton = {
                OutlinedButton(
                    onClick = {
                        pendingDeleteStale = false
                        panelVm.deleteStaleAudio()
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingDeleteStale = false }) { Text("Keep") }
            },
            title = { Text("Delete stale audio?") },
            text = {
                Text(
                    "Stale chapters lose their audio and go back to having no audio. " +
                        "Making them again uses the current voices. " +
                        "This cannot be undone."
                )
            }
        )
    }
}

/**
 * OPEN1/OPEN5: the gate's full-screen message with a way forward. The
 * message is either a named failure or the stuck-watchdog body.
 */
@Composable
private fun GateCard(
    message: String,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRetry) { Text("Retry") }
        TextButton(onClick = onBack) { Text("Back") }
    }
}

/**
 * RN9: rendered-only chapter entries with playlist (media) indexes.
 *
 * The player playlist holds rendered chapters only, so its rows carry
 * media indexes (not manifest positions): jumps and the current marker
 * stay correct on sparse books. Titles and durations come from the
 * manifest; unrendered chapters have no row here (the hub list owns
 * them).
 */
private fun renderedMediaEntries(state: app.auloud.player.render.RenderPanelState): List<ChapterEntry> {
    val manifest = state.manifest ?: return emptyList()
    val map = buildChapterMediaMap(manifest)
    val sorted = manifest.chapters.sortedBy { it.index }
    return sorted.mapIndexedNotNull { pos, chapter ->
        val media = map.mediaIndexOf(pos) ?: return@mapIndexedNotNull null
        ChapterEntry(
            index = media,
            title = chapter.title,
            durationMs = chapter.durationMs ?: 0L
        )
    }
}

/**
 * RN9: debug overlay section for the hub (debug builds only).
 *
 * Battery temperature reads the sticky battery broadcast; spool size
 * walks the render spool dir; both refresh every 3 s off the
 * composition path. The job file knows chapters, not sentences, so the
 * sentence slot points at the live render notification.
 */
@Composable
private fun RenderDebugSection(
    bookId: String,
    panelVm: RenderPanelViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val panelState by panelVm.state.collectAsState()
    var batteryTempC by remember(bookId) { mutableStateOf<Float?>(null) }
    var spoolBytes by remember(bookId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(bookId) {
        while (true) {
            batteryTempC = readBatteryTempC(appContext)
            spoolBytes = withContext(Dispatchers.IO) { readSpoolBytes(appContext, bookId) }
            delay(3_000L)
        }
    }
    val chapterText = remember(panelState.jobCurrentNumber, panelState.jobDone, panelState.jobTotal) {
        if (panelState.jobState == RenderJobState.RUNNING && panelState.jobTotal > 0) {
            "${minOf(panelState.jobDone + 1, panelState.jobTotal)} of ${panelState.jobTotal}"
        } else {
            "idle"
        }
    }
    RenderDebugOverlay(
        chapterText = chapterText,
        sentenceText = "live in notification",
        batteryTempC = batteryTempC,
        spoolBytes = spoolBytes,
        modifier = modifier
    )
}

/** RN9: sticky-broadcast battery temperature in Celsius (null when absent). */
private fun readBatteryTempC(appContext: Context): Float? {
    return try {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE) null else tenths / 10f
    } catch (_: Exception) {
        null
    }
}

/** RN9: render spool size for [bookId] (null when the spool dir is absent). */
private fun readSpoolBytes(appContext: Context, bookId: String): Long? {
    return try {
        val dir = File(RenderServicePolicy.spoolDirFor(appContext.cacheDir.absolutePath, bookId))
        if (!dir.isDirectory) return null
        var total = 0L
        for (file in dir.walkTopDown()) {
            if (file.isFile) total += file.length()
        }
        total
    } catch (_: Exception) {
        null
    }
}

private const val TAG = "AuloudRender"
