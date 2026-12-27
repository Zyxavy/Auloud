package app.auloud.player.reader

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import app.auloud.player.BuildConfig
import app.auloud.player.battery.BatteryPromptDialog
import app.auloud.player.battery.BatteryPromptLogic
import app.auloud.player.battery.BatterySettingsIntents
import app.auloud.player.battery.PrefsBatteryPromptStore
import app.auloud.player.bundle.BundleParser
import app.auloud.player.data.ProgressRepository
import app.auloud.player.library.BookUiModel
import app.auloud.player.playback.PlaybackController
import app.auloud.player.playback.PlaybackIntents
import app.auloud.player.R
import app.auloud.player.playback.ListenPane
import app.auloud.player.playback.ReaderDebugOverlay
import app.auloud.player.playback.SleepOption
import app.auloud.player.playback.StreamSidMonitor
import app.auloud.player.playback.cycleSleepOption
import app.auloud.player.playback.skipTarget
import app.auloud.player.playback.sleepCycleBase
import app.auloud.player.playback.nextSpeed
import app.auloud.player.playback.readTotalPssMb
import app.auloud.player.playback.sendSleepOption
import app.auloud.player.render.ChapterStaleState
import app.auloud.player.render.RenderService
import app.auloud.player.render.RerenderMode
import app.auloud.player.render.StaleBookData
import app.auloud.player.render.StaleBookScan
import app.auloud.player.render.bannerFor
import app.auloud.player.render.rerenderModeName
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.settings.ReaderModeStore
import app.auloud.player.storage.BundleStorage
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.tts.bookVoiceVersionOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * RA7: one book's screen across all three modes.
 *
 * The mode is a persisted global setting (restored on launch, shared by
 * every book); the saved playback position is the single shared place
 * (never stored per mode), so switching modes only changes what plays and
 * what shows. RD5c: Listen and Read along (the former Read + listen)
 * share [ReaderSession] below; the old Read-only mode is no longer offered.
 *
 * IN9: unrendered books (2.0 `none`/`partial`, detected from the manifest
 * `render_state` with the library chip map as the pre-load hint) open the
 * RN9 render hub ([PartialBookScreen]): the panel plus per-chapter Read
 * (read-only [UnrenderedBookScreen]) and Listen routing. No service, no
 * controller and no audio controls play before a chapter is chosen, and
 * the Listen modes stay disabled at book level with the render hint. The
 * stored global mode is left untouched, so returning to a rendered book
 * keeps its mode. [UnrenderedBookScreen] stays as the hub's Read
 * destination.
 *
 * VS5: fully rendered (2.0 `complete`) books gain the stale-voice surface
 * (D-115, D-119): the manifest load also classifies every chapter through
 * [StaleBookScan] (sequential chapter reads off the composition path),
 * and the chapter-list overlays in Listen and Read branches show badges,
 * the mixed-voice banner and re-render actions plus the [BookVoiceHost]
 * entry point (VS4 noted complete books had none). Read-only and legacy
 * books scan as null and show no stale UI; the Voices entry still opens
 * (the voice screen renders its read-only face).
 */
@Composable
fun BookScreen(
    book: BookUiModel,
    storage: BundleStorage,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    progress: ProgressRepository,
    continueMode: ReaderMode? = null,
    openGeneration: Boolean = false,
    onBookChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    // Opening another book stops the previous book's live voice. Record
    // this reader even before a stream exists: a load that finishes after
    // the user moved on must not start talking under the new book. The
    // monitor claims a start before its TTS build, so the check below also
    // cancels one that has not begun speaking. Same-book opens are left
    // alone.
    LaunchedEffect(book.id) {
        StreamSidMonitor.opened(book.id)
        val streaming = StreamSidMonitor.bookId
        if (streaming != null && streaming != book.id) {
            try {
                appContext.startService(
                    PlaybackIntents.serviceIntent(appContext)
                        .putExtra(PlaybackIntents.EXTRA_BOOK_ID, book.id)
                        .putExtra(PlaybackIntents.EXTRA_STOP_STREAM_IF_OTHER, true)
                )
            } catch (e: Exception) {
                Log.w(TAG, "stop other book's stream: ${e.message}")
            }
        }
    }
    val modeStore = remember(appContext) { PrefsReaderModeStore.fromContext(appContext) }
    // RD5c: a saved Read (old setting) opens as Read along; Read is no longer offered.
    var mode by remember(book.id, continueMode) {
        mutableStateOf(shownMode(modeStore.bookMode(book.id), continueMode))
    }
    // CP3: shared chapter list for both branches (null = not loaded yet,
    // emptyList = manifest unreadable). Loaded once per book here; the
    // reader branch keeps its own textPaths load unchanged below.
    var chapters by remember(book.id) { mutableStateOf<List<ChapterEntry>?>(null) }
    // IN9: manifest render_state (null = not loaded yet). The library chip
    // map ([BookUiModel.renderState]) is the pre-load hint; the manifest is
    // truth once read (a stale map after a Slice 10 render must not keep a
    // now-complete book read-only).
    var manifestRenderState by remember(book.id) { mutableStateOf<String?>(null) }
    var manifestLoaded by remember(book.id) { mutableStateOf(false) }
    // OPEN1: the chapter list must never spin forever (a stuck read left
    // owners on "Loading book…" with no way forward). [chapterError]
    // surfaces the failure in the hub with a retry; [loadTick] re-runs
    // the load below.
    var chapterError by remember(book.id) { mutableStateOf<String?>(null) }
    var loadTick by remember(book.id) { mutableIntStateOf(0) }
    // OPEN5: effect-run counters for the gate diagnostics (shown when a
    // gate sits with no error: proves whether the loader ran at all).
    var loadSignals by remember(book.id) { mutableStateOf(LoadSignals()) }
    var showChapters by remember(book.id) { mutableStateOf(false) }
    // VS5: staleness for complete books (null = not loaded yet, or no
    // stale UI: read-only, legacy, or nothing rendered). Reloaded with
    // [staleTick] after the voice screen closes (voices may have changed).
    var staleData by remember(book.id) { mutableStateOf<StaleBookData?>(null) }
    var staleTick by remember(book.id) { mutableIntStateOf(0) }
    var showBookVoices by remember(book.id) { mutableStateOf(false) }
    val voiceGlobals = remember(book.id) { PrefsTtsStore.fromContext(appContext) }
    val staleVersionOf = remember(book.id) { bookVoiceVersionOf(appContext) }
    // Hoisted persist + state: both branches route mode changes through
    // here, so the setting and the UI can never disagree.
    val changeMode: (ReaderMode) -> Unit = {
        modeStore.setBookMode(book.id, it)
        mode = it
    }
    // VS5: re-render start for complete books (STALE_ONLY; the chapter
    // list passes the tapped or current chapter, so it renders first).
    fun startBookRerender(readingChapter: Int) {
        try {
            appContext.startService(
                RenderService.startRerenderIntent(
                    appContext,
                    book.id,
                    readingChapter,
                    rerenderModeName(RerenderMode.STALE_ONLY)
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "re-render start failed: ${e.message}")
        }
    }
    LaunchedEffect(book.id, staleTick, loadTick) {
        loadSignals = loadSignals.copy(started = loadSignals.started + 1)
        Log.d(TAG, "chapter load start id=${book.id} dir=${book.bundleDir}")
        val started = android.os.SystemClock.uptimeMillis()
        val result = loadChapterList(storage, book.bundleDir)
        if (result is ChapterLoadResult.Failed) {
            Log.w(TAG, "chapter load failed id=${book.id} timedOut=${result.timedOut}")
            chapterError = result.message
            chapters = emptyList()
            loadSignals = loadSignals.copy(finished = loadSignals.finished + 1)
            return@LaunchedEffect
        }
        result as ChapterLoadResult.Ready
        val parsed = result.manifest
        Log.d(TAG, "chapter load done id=${book.id} in ${android.os.SystemClock.uptimeMillis() - started}ms")
        chapterError = null
        chapters = result.chapters
        manifestRenderState = result.renderState
        manifestLoaded = true
        // VS5: stale scan for complete books only (the same effect keeps
        // one manifest read; hub books own their scan in the panel VM).
        staleData = if (parsed != null && parsed.renderState == "complete") {
            StaleBookScan.scanStored(parsed, storage, book.bundleDir, voiceGlobals, staleVersionOf)
        } else {
            null
        }
        loadSignals = loadSignals.copy(finished = loadSignals.finished + 1)
    }
    // IN9: read-only routing. The manifest wins once loaded; before that the
    // library map decides (a just-imported book shows read-only immediately
    // instead of flashing the player and starting a service the gate stops).
    val effectiveRenderState = if (manifestLoaded) manifestRenderState else book.renderState
    // RN9 fix: `none` (fresh imports) and `partial` books open the hub
    // (render panel plus per-chapter reader/player routing). Rendered
    // books (1.x null, 2.0 `complete`) fall through to the player/reader
    // below; unknown values fall through to the read-only screen.
    if (shouldOpenRenderHub(effectiveRenderState)) {
        PartialBookScreen(
            book = book,
            storage = storage,
            progress = progress,
            onBack = onBack,
            modifier = modifier,
            chapters = chapters,
            loadingError = chapterError,
            loadSignals = loadSignals,
            onRetryLoading = { loadTick++ },
            continueMode = continueMode,
            openGeneration = openGeneration,
            onBookChanged = onBookChanged
        )
        return
    }
    if (!isListenAvailable(effectiveRenderState)) {
        UnrenderedBookScreen(
            book = book,
            storage = storage,
            progress = progress,
            onBack = onBack,
            modifier = modifier,
            chapters = chapters,
            showChapters = showChapters,
            loadSignals = loadSignals,
            onRetryLoading = { loadTick++ },
            onOpenChapters = { showChapters = true },
            onDismissChapters = { showChapters = false }
        )
        return
    }
    LaunchedEffect(book.id, manifestLoaded) {
        if (manifestLoaded) modeStore.rememberBookMode(book.id, mode)
    }
    // VS5: book voice screen for complete books (the entry point VS4
    // noted was missing). Back returns here; closing refreshes the stale
    // states (voices may have changed) and rescans the library chips.
    if (showBookVoices) {
        BookVoiceHost(
            book = book,
            storage = storage,
            progress = progress,
            onBack = {
                showBookVoices = false
                staleTick++
            },
            onBookChanged = {
                staleTick++
                onBookChanged()
            },
            modifier = modifier
        )
        return
    }
    // VS5: stale chapter-list inputs for complete books (null map hides
    // every stale piece; the Voices entry shows whenever the manifest
    // loaded, so read-only books still reach the read-only face).
    val staleStates = staleData?.states
    val staleBanner = staleData?.summary?.let(::bannerFor)?.text
    val staleCount = staleData?.summary?.stale ?: 0
    ReaderSession(
        book = book,
        mode = mode,
        modeStore = modeStore,
        storage = storage,
        onModeChange = changeMode,
        onBack = onBack,
        modifier = modifier,
        chapters = chapters,
        showChapters = showChapters,
        onOpenChapters = { showChapters = true },
        onDismissChapters = { showChapters = false },
        staleStateOf = staleStates?.let { states ->
            { pos: Int -> states[pos] ?: ChapterStaleState.NOT_RENDERED }
        },
        staleBannerText = staleBanner,
        staleCount = staleCount,
        onRerenderStale = staleStates?.let { { pos: Int -> startBookRerender(pos) } },
        onRerenderChapter = staleStates?.let { { pos: Int -> startBookRerender(pos) } },
        onOpenVoices = if (manifestLoaded) {
            { showBookVoices = true }
        } else {
            null
        }
    )
}

/**
 * RD5c: one host for rendered books in both switch positions. Owns the
 * [PlaybackController] (same lifecycle as the old player screen's), so
 * flipping "Read along" never reconnects or stops audio. The reader (and
 * its [ReaderViewModel] and text path load) exists only while Read along
 * is on, via [ReaderPane] inside [BookLayout].
 */
@Composable
private fun ReaderSession(
    book: BookUiModel,
    mode: ReaderMode,
    modeStore: ReaderModeStore,
    storage: BundleStorage,
    onModeChange: (ReaderMode) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * CP3: shared chapter list from BookScreen (null = not loaded yet).
     * Jump uses this session's controller ([PlaybackController.seekToChapter]);
     * the reader ViewModel reloads text on snapshot chapter change.
     */
    chapters: List<ChapterEntry>? = null,
    showChapters: Boolean = false,
    onOpenChapters: () -> Unit = {},
    onDismissChapters: () -> Unit = {},
    /**
     * VS5: stale chapter-list inputs for complete books (all default to
     * hidden; BookScreen supplies them from its [StaleBookScan]). Delete
     * stays hub-only, so there is no delete callback here.
     */
    staleStateOf: ((Int) -> ChapterStaleState)? = null,
    staleBannerText: String? = null,
    staleCount: Int = 0,
    onRerenderStale: ((Int) -> Unit)? = null,
    onRerenderChapter: ((Int) -> Unit)? = null,
    onOpenVoices: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val controller = remember(book.id) { PlaybackController(appContext, scope) }
    val playbackState by controller.state.collectAsState()
    val readAlong = mode == ReaderMode.ReadListen
    // RD6b: text options live here so the app bar action and the reader share them.
    val textOptions = rememberTextOptions(modeStore, book.id)
    var showTextOptions by remember(book.id) { mutableStateOf(false) }

    val batteryStore = remember(appContext) { PrefsBatteryPromptStore.fromContext(appContext) }
    var showBatteryDialog by remember(book.id) { mutableStateOf(false) }
    // RA8: speed + sleep timer (persisted speed, local timer cycle; the
    // countdown lives in the service, its remaining arrives via state).
    val speedStore = remember(appContext) { PrefsReaderModeStore.fromContext(appContext) }
    var speed by remember(book.id) { mutableStateOf(speedStore.playbackSpeed()) }
    var sleepOption by remember(book.id) { mutableStateOf(SleepOption.Off) }

    LaunchedEffect(book.id) {
        val intent = PlaybackIntents.serviceIntent(appContext)
            .putExtra(PlaybackIntents.EXTRA_BOOK_ID, book.id)
        if (PlaybackIntents.startFromReader(appContext, intent)) controller.connect() else onBack()
    }
    DisposableEffect(book.id) {
        onDispose { controller.release() }
    }

    // Keep-screen-on while the reader is visible (never with Read along
    // off, so the screen may turn off while listening).
    val keepScreenOnSetting = remember { modeStore.keepScreenOn() }
    val keepOn = shouldKeepScreenOn(mode, keepScreenOnSetting)
    val view = LocalView.current
    DisposableEffect(keepOn) {
        val previous = view.keepScreenOn
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = previous }
    }

    // CP3: chapter list overlays the book screen; this session still owns the
    // controller, so jumps keep the shared position rules and the
    // ReaderViewModel reloads text on the snapshot chapter change.
    if (showChapters) {
        ChapterListScreen(
            entries = chapters ?: emptyList(),
            currentIndex = playbackState.chapterIndex,
            onJump = {
                controller.seekToChapter(it)
                onDismissChapters()
            },
            onBack = onDismissChapters,
            modifier = modifier,
            staleStateOf = staleStateOf,
            staleBannerText = staleBannerText,
            staleCount = staleCount,
            onRerenderStale = onRerenderStale,
            onRerenderChapter = onRerenderChapter,
            onDeleteStaleAudio = null,
            onOpenVoices = onOpenVoices
        )
    } else {
        val durationsMs = remember(chapters) { chapters?.map { it.durationMs } ?: emptyList() }
        Column(modifier = modifier.fillMaxSize()) {
            AuloudTopAppBar(
                title = book.title,
                onBack = onBack,
                actions = {
                    if (readAlong) {
                        AppBarAction(R.drawable.ic_format_size, "Text options", { showTextOptions = true })
                    }
                    FindInBookAction(book, storage)
                    AppBarAction(R.drawable.ic_format_list_bulleted, "Chapters", onOpenChapters)
                }
            )
            BookLayout(
                readAlong = readAlong,
                modifier = Modifier.weight(1f),
                player = { compact ->
                    Column {
                        ListenPane(
                            book = book,
                            state = playbackState,
                            durationsMs = durationsMs,
                            compact = compact,
                            speed = speed,
                            sleepRemainingMs = playbackState.sleepRemainingMs,
                            onPrevious = controller::previousChapter,
                            onBack30 = { controller.seekTo(skipTarget(playbackState, -30_000L)) },
                            onPlayPause = {
                                if (!playbackState.isPlaying &&
                                    BatteryPromptLogic.shouldShowPrompt(
                                        batteryStore.wasShown(),
                                        BatterySettingsIntents.isExemptionGranted(appContext)
                                    )
                                ) {
                                    showBatteryDialog = true
                                }
                                controller.playOrRestart()
                            },
                            onForward30 = { controller.seekTo(skipTarget(playbackState, 30_000L)) },
                            onNext = controller::nextChapter,
                            onSpeed = {
                                val next = nextSpeed(speed)
                                controller.setSpeed(next)
                                speed = next
                            },
                            onSleep = {
                                sleepOption = cycleSleepOption(sleepCycleBase(sleepOption, playbackState.sleepRemainingMs))
                                sendSleepOption(appContext, sleepOption)
                            },
                            onOpenVoices = onOpenVoices,
                            onDismissNotice = controller::clearSkipNotice
                        )
                        ReadAlongRow(
                            checked = readAlong,
                            onCheckedChange = {
                                onModeChange(if (it) ReaderMode.ReadListen else ReaderMode.Listen)
                            },
                            horizontalPadding = if (compact) 16.dp else 24.dp
                        )
                    }
                },
                reader = {
                    ReaderPane(
                        book = book,
                        storage = storage,
                        textOptions = textOptions,
                        showTextOptions = showTextOptions,
                        dismissOptions = { showTextOptions = false },
                        controller = controller,
                        onBack = onBack
                    )
                }
            )
        }
    }


    if (showBatteryDialog) {
        BatteryPromptDialog(
            onOpenSettings = {
                batteryStore.markShown()
                showBatteryDialog = false
                BatterySettingsIntents.openBatterySettings(appContext)
            },
            onDismiss = {
                batteryStore.markShown()
                showBatteryDialog = false
            }
        )
    }
}

/** 48 dp "Read along" switch row (the whole row toggles). */
@Composable
private fun ReadAlongRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    horizontalPadding: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Read along", style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * The reader half of the book screen. Composed only while Read along is on,
 * so the [ReaderViewModel] and the chapter text load exist only then and are
 * cleared when the switch goes off. Chapter text paths resolve from the
 * bundle manifest; a manifest read failure just means every chapter reports
 * "text unavailable" (RA10).
 */
@Composable
private fun ReaderPane(
    book: BookUiModel,
    storage: BundleStorage,
    textOptions: TextOptionsState,
    showTextOptions: Boolean,
    dismissOptions: () -> Unit,
    controller: PlaybackController,
    onBack: () -> Unit
) {
    var textPaths by remember(book.id) { mutableStateOf<List<String>?>(null) }
    var sourceManifest by remember(book.id) { mutableStateOf<app.auloud.player.bundle.Manifest?>(null) }
    val viewModel = remember(book.id) {
        ReaderViewModel(
            playback = controller.state,
            storage = storage,
            textPathForChapter = { index -> textPaths?.getOrNull(index) },
            onSeekTo = controller::seekTo,
            onPlay = controller::play
        )
    }
    val readerState by viewModel.state.collectAsState()
    val pdfContext = LocalContext.current.applicationContext
    // RA10/IN9/RD6b: font size and dialogue marking (1.x books have no dialogue
    // speakers, so the default-on setting changes nothing there) are persisted
    // settings that the text options sheet changes at once.
    DisposableEffect(viewModel) {
        onDispose { viewModel.clear() }
    }
    // Manifest chapter text paths (IO-bound, once per book). A late arrival
    // retries the current chapter: the first load attempt runs before this
    // finishes and reports "no text listed" until then.
    LaunchedEffect(book.id) {
        val root = book.bundleDir.trimEnd('/')
        val manifest = withContext(Dispatchers.IO) {
            try {
                val raw = storage.readText("$root/manifest.json")
                BundleParser.parseText(raw).getOrNull()
            } catch (_: Exception) {
                null
            }
        }
        textPaths = manifest?.chapters.orEmpty().map { "$root/${it.text}" }
        sourceManifest = manifest
    }
    LaunchedEffect(textPaths) {
        if (textPaths != null) viewModel.retryCurrentChapter()
    }
    val timings = rememberRecordedTimings(
        book, storage, sourceManifest?.chapters?.getOrNull(readerState.chapterIndex), readerState.chapter
    )
    DisposableEffect(controller, timings.words) {
        controller.trackRecordedWords = timings.words != null
        onDispose { controller.trackRecordedWords = false }
    }
    if (showTextOptions) {
        TextOptionsSheet(textOptions, timingControls = { timings.Controls() }, onDismiss = dismissOptions)
    }
    Column(modifier = Modifier.fillMaxSize()) {
        ReaderScreen(
            state = readerState.copy(spokenRange = timings.words?.at(readerState.currentSid, readerState.positionMs)),
            onBack = onBack,
            showTopBar = false,
            fontSize = textOptions.fontSize,
            onUserScroll = viewModel::onUserScrolled,
            onBackToNow = viewModel::onBackToNow,
            onSentenceTap = viewModel::onSentenceTap,
            onTopVisibleSentence = viewModel::onTopVisibleSid,
            onConfirmTapJump = viewModel::confirmTapJump,
            onDismissTapJump = viewModel::dismissTapJump,
            dialogueMarking = textOptions.dialogueMarking,
            lineSpacing = textOptions.lineSpacing,
            speakerNames = textOptions.speakerNames,
            sepia = textOptions.sepia,
            paged = textOptions.paged,
            pageBookId = book.id,
            onOpenMarkedChapter = controller::seekToChapter,
            originalPdf = remember(storage, book.bundleDir, sourceManifest) {
                originalPdfSource(storage, book.bundleDir, sourceManifest)
            },
            onReadPdfPage = { page, selected ->
                val paths = textPaths.orEmpty()
                val target = pdfSpeechTarget(page, readerState.chapterIndex, readerState.chapter, paths.size, selected) { index ->
                    app.auloud.player.bundle.ChapterTextLoader.load(storage, paths[index]).getOrNull()
                }
                target != null && PlaybackIntents.startFromReader(
                    pdfContext, PlaybackIntents.playSentence(pdfContext, book.id, target.chapterIndex, target.sid, target.startMs)
                )
            },
            originalEpub = originalEpubSource(storage, book.bundleDir, sourceManifest),
            originalNotice = originalOmissionNotice(sourceManifest),
            modifier = Modifier.weight(1f)
        )
        // RA9: debug-build-only sync section (sid, highlight lag, PSS).
        // Gated like PlayerScreen's overlay: unreachable in release builds.
        if (BuildConfig.DEBUG) {
            var pssMb by remember(book.id) { mutableIntStateOf(-1) }
            val appContext = LocalContext.current.applicationContext
            LaunchedEffect(book.id) {
                while (true) {
                    pssMb = readTotalPssMb(appContext)
                    delay(3_000L)
                }
            }
            ReaderDebugOverlay(
                sid = readerState.currentSid,
                lagAvgMs = readerState.lagAvgMs,
                lagMaxMs = readerState.lagMaxMs,
                pssMb = pssMb
            )
        }
    }
}

private const val TAG = "AuloudBook"

/** Shared Read/Listen/Read+listen row (reader mode bar and Listen player).
 *
 * IN9: [listenEnabled] false disables the Listen and Read + listen buttons
 * and shows [listenHint] below (unrendered books); the defaults render
 * exactly as before.
 */
@Composable
internal fun ModeSwitcherRow(
    mode: ReaderMode,
    onMode: (ReaderMode) -> Unit,
    modifier: Modifier = Modifier,
    listenEnabled: Boolean = true,
    listenHint: String? = null
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ModeButton(label = "Read", selected = mode == ReaderMode.Read, onClick = { onMode(ReaderMode.Read) })
            ModeButton(
                label = "Listen",
                selected = mode == ReaderMode.Listen,
                onClick = { onMode(ReaderMode.Listen) },
                enabled = listenEnabled
            )
            ModeButton(
                label = "Read + listen",
                selected = mode == ReaderMode.ReadListen,
                onClick = { onMode(ReaderMode.ReadListen) },
                enabled = listenEnabled
            )
        }
        if (!listenEnabled && listenHint != null) {
            Text(
                text = listenHint,
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
    }
}

/**
 * One option of the mode row. A single selectable node: the label sits in the
 * clickable (TalkBack reads "Read, selected, radio button"), at least 48 dp
 * tall, and the filled look follows [selected].
 */
@Composable
private fun ModeButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    val scheme = MaterialTheme.colorScheme
    val content = (if (selected) scheme.onPrimary else scheme.primary)
        .copy(alpha = if (enabled) 1f else 0.38f)
    Surface(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) scheme.primary.copy(alpha = if (enabled) 1f else 0.12f) else Color.Transparent,
        contentColor = content,
        border = if (selected) null else BorderStroke(1.dp, scheme.outline.copy(alpha = if (enabled) 1f else 0.12f))
    ) {
        Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
