package app.auloud.player.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import app.auloud.player.ui.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import app.auloud.player.bundle.Manifest
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.data.ProgressRepository
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.library.BookUiModel
import app.auloud.player.playback.PlaybackController
import app.auloud.player.playback.PlaybackIntents
import app.auloud.player.playback.StreamSidMonitor
import app.auloud.player.playback.TransientNotice
import app.auloud.player.playback.VoiceWarmer
import app.auloud.player.playback.nextSpeed
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.settings.debugLog
import app.auloud.player.storage.BundleStorage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Reader and live voice controls for unrendered and partially rendered books.
 * [UnrenderedReaderViewModel] loads one chapter's JSON at a time and saves
 * the reading position as chapter and sentence ID.
 *
 * Chapter text paths resolve from the bundle manifest; a manifest read
 * failure means every chapter reports "text unavailable" (same RA10 rule as
 * the timed reader). [chapters] arrives from the host ([BookScreen], or the
 * hub passing the same list through; null = not loaded yet); text paths load
 * here once per book.
 *
 * API 24 safe: Compose + coroutines only.
 */
@Composable
fun UnrenderedBookScreen(
    book: BookUiModel,
    storage: BundleStorage,
    progress: ProgressRepository,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    // OPEN6: required, not defaulted: a host that omits these leaves the
    // gate waiting on a list nobody loads (the hub's reader route did).
    chapters: List<ChapterEntry>?,
    /** OPEN5: chapter-load run counters for the gate diagnostic. */
    loadSignals: LoadSignals,
    /** OPEN5: retry for the chapter-list gate (the host's load). */
    onRetryLoading: () -> Unit,
    showChapters: Boolean = false,
    onOpenChapters: () -> Unit = {},
    onDismissChapters: () -> Unit = {},
    /**
     * Back to the render hub (PartialBookScreen sets this; null hides the
     * Render menu item, so standalone uses stay exactly as before).
     */
    onOpenRender: (() -> Unit)? = null,
    /**
     * ST7-fix: manifest chapter position to start streaming on open
     * ("Listen now" from the hub, null = read-only open as before).
     */
    autoPlayChapter: Int? = null,
    onSearchPlay: (Int, Boolean) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val modeStore = remember(appContext) { PrefsReaderModeStore.fromContext(appContext) }
    var textPaths by remember(book.id) { mutableStateOf<List<String>?>(null) }
    // OPEN3: a bare read here (no timeout) was the last gate that could
    // spin `Loading book…` forever; it now shares the guarded load and
    // shows its named failure with a retry.
    var pathsError by remember(book.id) { mutableStateOf<String?>(null) }
    var pathsTick by remember(book.id) { mutableIntStateOf(0) }
    var manifest by remember(book.id) { mutableStateOf<Manifest?>(null) }
    LaunchedEffect(book.id, pathsTick) {
        pathsError = null
        when (val loaded = loadChapterList(storage, book.bundleDir)) {
            is ChapterLoadResult.Ready -> {
                manifest = loaded.manifest
                val root = book.bundleDir.trimEnd('/')
                textPaths = loaded.manifest?.chapters?.map { chapter ->
                    "$root/${chapter.text}"
                } ?: emptyList()
            }
            is ChapterLoadResult.Failed -> pathsError = loaded.message
        }
    }
    val paths = textPaths
    val entries = chapters
    val loadError = pathsError
    // OPEN5: the same ticking-seconds watchdog as the hub (either load
    // can be the one this gate waits on: the host's chapter list or
    // this screen's paths).
    var loadingSecs by remember(book.id) { mutableIntStateOf(0) }
    LaunchedEffect(book.id, paths == null || entries == null) {
        loadingSecs = 0
        while (paths == null || entries == null) {
            delay(1_000L)
            loadingSecs++
        }
    }
    if (loadError != null) {
        UnrenderedLoadError(
            message = loadError,
            onRetry = { pathsTick++ },
            onBack = onBack,
            modifier = modifier
        )
        return
    }
    if (paths == null || entries == null) {
        val stuck = stuckWaitText(
            loadingSecs,
            listOf(
                if (entries == null) {
                    "chapter list: still waiting (${loadSignalText(loadSignals)}; no error)"
                } else {
                    "chapter list: ready (${entries.size} chapters)"
                },
                if (paths == null) "text paths: still waiting (no error)" else "text paths: ready",
                "folder: ${book.bundleDir}"
            )
        )
        if (stuck != null) {
            UnrenderedLoadError(
                message = stuck,
                onRetry = {
                    onRetryLoading()
                    pathsTick++
                },
                onBack = onBack,
                modifier = modifier
            )
            return
        }
        UnrenderedLoading(onBack = onBack, secs = loadingSecs, modifier = modifier)
        return
    }
    UnrenderedContent(
        book = book,
        storage = storage,
        progress = progress,
        textPaths = paths,
        entries = entries,
        showChapters = showChapters,
        onOpenChapters = onOpenChapters,
        onDismissChapters = onDismissChapters,
        onBack = onBack,
        modifier = modifier,
        onOpenRender = onOpenRender,
        autoPlayChapter = autoPlayChapter,
        manifest = manifest,
        onSearchPlay = onSearchPlay
    )
}

@Composable
private fun UnrenderedContent(
    book: BookUiModel,
    storage: BundleStorage,
    progress: ProgressRepository,
    textPaths: List<String>,
    entries: List<ChapterEntry>,
    showChapters: Boolean,
    onOpenChapters: () -> Unit,
    onDismissChapters: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenRender: (() -> Unit)? = null,
    autoPlayChapter: Int? = null,
    manifest: Manifest? = null,
    onSearchPlay: (Int, Boolean) -> Unit
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val modeStore = remember(appContext) { PrefsReaderModeStore.fromContext(appContext) }
    var speed by remember(book.id) { mutableStateOf(modeStore.playbackSpeed()) }
    // ST5: live audio attachment.
    val scope = rememberCoroutineScope()
    val controller = remember(appContext, book.id) { PlaybackController(appContext, scope) }
    LaunchedEffect(book.id) { controller.connect() }
    val live = remember(book.id) {
        LiveStream(
            // Another book's stream must not drive this reader, even for
            // the moment before the service stops it.
            sid = controller.state.map { state ->
                state.streamSid.takeIf { state.streamBookId == book.id }
            }.stateIn(scope, SharingStarted.Eagerly, null),
            chapterPos = controller.state.map { state ->
                state.streamChapterPos.takeIf { state.streamBookId == book.id }
            }.stateIn(scope, SharingStarted.Eagerly, null),
            restartAt = { index ->
                // The session can still hold another book's rendered
                // queue; only seek when this book's live stream is the
                // thing attached.
                val state = controller.state.value
                if (state.streamBookId == book.id && state.streamSid != null) {
                    controller.seekToSentence(index)
                    controller.play()
                }
            },
            seekToChapter = { pos ->
                PlaybackIntents.startFromReader(
                    appContext,
                    PlaybackIntents.serviceIntent(appContext)
                        .putExtra(PlaybackIntents.EXTRA_BOOK_ID, book.id)
                        .putExtra(PlaybackIntents.EXTRA_STREAM_CHAPTER, pos)
                )
                Unit
            },
            nextChapter = controller::streamNextChapter,
            previousChapter = controller::streamPreviousChapter
        )
    }
    val viewModel = remember(book.id) {
        UnrenderedReaderViewModel(
            bookId = book.id,
            storage = storage,
            textPathForChapter = { index -> textPaths.getOrNull(index) },
            chapterCount = entries.size,
            progress = progress,
            live = live,
            isImporting = {
                try {
                    storage.exists(
                        "${book.bundleDir.trimEnd('/')}/${IngestPipeline.IMPORTING_FILENAME}"
                    )
                } catch (_: Exception) {
                    false
                }
            }
        )
    }
    DisposableEffect(book.id) {
        onDispose {
            viewModel.clear()
            controller.release()
        }
    }
    val unrendered by viewModel.state.collectAsState()
    val playerState by controller.state.collectAsState()
    val playingLiveHere = playerState.streamBookId == book.id && playerState.isPlaying
    LaunchedEffect(book.id, playingLiveHere) {
        if (playingLiveHere) modeStore.rememberBookMode(book.id, ReaderMode.ReadListen)
    }
    val spokenWord by StreamSidMonitor.wordRange.collectAsState()
    // Preload the stream's voices (Google TTS takes 4 to 5 s per voice on first use). A stream that is
    // starting loads the narrator itself, so only the dialogue voice is warmed then.
    val streamStarting = autoPlayChapter != null || playerState.streamBookId != null
    LaunchedEffect(manifest, streamStarting) { manifest?.let { VoiceWarmer.warm(appContext, it, streamStarting) } }
    // ST7-fix: one shared "start the stream here" for the live bar and
    // the mode row (the service auto-plays fresh loads and jumps, so
    // this is safe before the controller connects). A stream already
    // attached to this book resumes where it is: re-sending the chapter
    // extra would restart the chapter from sentence 1 after every pause.
    fun playLive() {
        // Timing probe: tap to first audio is measured from this line.
        debugLog("AuloudStream") { "listen tap attached=${playerState.streamBookId == book.id} t=${android.os.SystemClock.elapsedRealtime()}" }
        if (playerState.streamBookId == book.id) {
            if (playerState.streamSid != null) controller.play()
            return
        }
        val started = PlaybackIntents.startFromReader(
            appContext,
            PlaybackIntents.serviceIntent(appContext)
                .putExtra(PlaybackIntents.EXTRA_BOOK_ID, book.id)
                .putExtra(
                    PlaybackIntents.EXTRA_STREAM_CHAPTER,
                    unrendered.chapterIndex
                )
        )
        if (started) controller.play()
    }
    // ST7-fix: "Listen now" opens already playing (hub autoplay target).
    LaunchedEffect(book.id, autoPlayChapter) {
        if (autoPlayChapter != null) {
            debugLog("AuloudStream") { "listen autoplay t=${android.os.SystemClock.elapsedRealtime()}" }
            val started = PlaybackIntents.startFromReader(
                appContext,
                PlaybackIntents.serviceIntent(appContext)
                    .putExtra(PlaybackIntents.EXTRA_BOOK_ID, book.id)
                    .putExtra(PlaybackIntents.EXTRA_STREAM_CHAPTER, autoPlayChapter)
            )
            if (started) controller.play()
        }
    }
    // Reading prefs read once per session (same rule as the timed reader:
    // the session remounts when returning from Settings).
    // RD6b: the text options sheet changes these at once.
    val textOptions = rememberTextOptions(modeStore, book.id)
    var showTextOptions by remember(book.id) { mutableStateOf(false) }
    var showFindInBook by remember(book.id) { mutableStateOf(false) }
    if (showFindInBook) {
        FindInBookDialog(book, storage, onClose = { showFindInBook = false }, onPlay = onSearchPlay)
    }
    val keepOn = shouldKeepScreenOn(ReaderMode.Read, remember { modeStore.keepScreenOn() })
    val view = LocalView.current
    DisposableEffect(keepOn) {
        val previous = view.keepScreenOn
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = previous }
    }
    val pdf = remember(storage, book.bundleDir, manifest) {
        originalPdfSource(storage, book.bundleDir, manifest)
    }
    var pdfVisible by remember(pdf) { mutableStateOf(pdf != null) }
    var chapterPage by remember(book.id) { mutableStateOf<Int?>(null) }
    var titlesChecked by remember(book.id, textPaths) { mutableStateOf(false) }
    var headings by remember(book.id, textPaths) { mutableStateOf<List<PdfChapter>?>(null) }
    if (showChapters && manifest?.type == "pdf" && entries.all { it.title.startsWith("Pages ") }) {
        LaunchedEffect(book.id, textPaths) {
            if (headings == null) {
                val candidates = pdfChapters(textPaths.size) { index ->
                    ChapterTextLoader.load(storage, textPaths[index]).getOrNull()
                }
                headings = candidates
            }
        }
        LaunchedEffect(book.id, headings != null, pdf) {
            val candidates = headings ?: return@LaunchedEffect
            if (pdf != null && !titlesChecked) {
                headings = refinePdfChapters(candidates, pdf, AndroidPdfPageSearchBackend(appContext))
                titlesChecked = true
            }
        }
        if (headings == null) {
            Column(modifier.padding(16.dp)) {
                Text("Finding chapters…")
                TextButton(onClick = onDismissChapters) { Text("Back") }
            }
            return
        }
        val targets = headings.orEmpty()
        if (targets.isNotEmpty()) {
            ChapterListScreen(
                entries = targets.mapIndexed { i, target ->
                    ChapterEntry(i, target.title, 0L, "p. " + target.page)
                },
                // Allow jumping back to the beginning even within the current section.
                currentIndex = -1,
                onJump = { row ->
                    val target = targets[row]
                    chapterPage = target.page
                    if (!pdfVisible) viewModel.openPdfChapter(target)
                    onDismissChapters()
                },
                onBack = onDismissChapters,
                modifier = modifier,
                isListening = false
            )
            return
        }
    }
    if (showChapters) {
        ChapterListScreen(
            entries = entries,
            currentIndex = unrendered.chapterIndex,
            onJump = {
                viewModel.jumpToChapter(it)
                onDismissChapters()
            },
            onBack = onDismissChapters,
            modifier = modifier,
            // RN7 deferred wiring: read-only rows mark the current
            // chapter "Reading", never "Now playing".
            isListening = false
        )
        return
    }
    val liveHere = playerState.streamBookId == book.id
    val wordRange = spokenWord?.takeIf { it.bookId == book.id && it.chapterPos == unrendered.chapterIndex }?.text
    // The controller snapshot precedes the view model's separate chapter and sid flows.
    // During preparation the saved reading cursor has no audible counterpart.
    val audibleSid = if (liveHere && playerState.streamChapterPos == unrendered.chapterIndex) {
        wordRange?.sid ?: playerState.streamSid
    } else null
    Column(modifier = modifier.fillMaxSize()) {
        // ST5: live voice bar.
        val sentences = remember(unrendered.chapter) {
            unrendered.chapter?.sentencesInOrder().orEmpty().filter { it.text.isNotBlank() }
        }
        val liveIndex = if (liveHere && playerState.streamChapterPos == unrendered.chapterIndex) {
            sentences.indexOfFirst { it.sid == playerState.streamSid }
        } else {
            -1
        }
        val playback = ReaderPlayback(
            playing = playingLiveHere,
            preparing = liveHere && playerState.streamSid == null,
            toggle = if (playingLiveHere) controller::pause else ::playLive,
            previous = { controller.stepLiveSentence(book.id, unrendered.chapterIndex, -1) },
            next = { controller.stepLiveSentence(book.id, unrendered.chapterIndex, 1) },
            canPrevious = liveIndex > 0,
            canNext = liveIndex in 0 until sentences.lastIndex,
            speed = speed,
            changeSpeed = {
                speed = nextSpeed(speed)
                controller.setSpeed(speed)
            }
        )
        TransientNotice(message = playerState.skipNotice, onDismiss = controller::clearSkipNotice)
        ReaderScreen(
            state = ReaderState(
                chapterIndex = unrendered.chapterIndex,
                chapter = unrendered.chapter,
                mode = ReaderMode.Read,
                follow = unrendered.follow,
                // ST5: the highlight follows the voice when live.
                currentSid = audibleSid ?: unrendered.currentSid,
                spokenRange = wordRange,
                positionMs = 0L,
                isPlaying = playerState.isPlaying && audibleSid != null,
                isTextLoading = unrendered.isTextLoading,
                textError = unrendered.textError,
                pendingTapSid = unrendered.pendingTapSid,
                textKind = unrendered.textKind
            ),
            onBack = onBack,
            fontSize = textOptions.fontSize,
            onOpenTextOptions = { showTextOptions = true },
            onUserScroll = viewModel::onUserScrolled,
            onBackToNow = viewModel::onBackToNow,
            onSentenceTap = viewModel::onSentenceTap,
            onTopVisibleSentence = viewModel::onTopVisibleSid,
            onConfirmTapJump = viewModel::confirmTapJump,
            onDismissTapJump = viewModel::dismissTapJump,
            onOpenChapters = onOpenChapters,
            onOpenRender = onOpenRender,
            onSpeak = ::playLive,
            onPreviousChapter = viewModel::previousChapter,
            onNextChapter = viewModel::nextChapter,
            canGoPrevious = unrendered.chapterIndex > 0,
            canGoNext = unrendered.chapterIndex < entries.size - 1,
            onRetryChapter = { viewModel.jumpToChapter(unrendered.chapterIndex) },
            loadingText = "Loading chapter ${unrendered.chapterIndex + 1}…",
            dialogueMarking = textOptions.dialogueMarking,
            lineSpacing = textOptions.lineSpacing,
            speakerNames = textOptions.speakerNames,
            sepia = textOptions.sepia,
            paged = textOptions.paged,
            pageBookId = book.id,
            onOpenMarkedChapter = viewModel::jumpToChapter,
            originalPdf = pdf,
            chapterPage = chapterPage,
            onChapterPageShown = { chapterPage = null },
            onPdfVisibility = { pdfVisible = it },
            pdfPlayback = playback,
            onReadPdfPage = { page, selected ->
                val target = pdfSpeechTarget(page, unrendered.chapterIndex, unrendered.chapter, textPaths.size, selected,
                    pdfChapterHint(entries, page)
                ) { index ->
                    ChapterTextLoader.load(storage, textPaths[index]).getOrNull()
                }
                val attached = controller.state.value
                val at = if (target != null && target.startMs == null &&
                    target.chapterIndex == unrendered.chapterIndex && attached.streamBookId == book.id &&
                    attached.streamChapterPos == target.chapterIndex && attached.streamSid != null
                ) sentences.indexOfFirst { it.sid == target.sid } else -1
                if (at >= 0) {
                    controller.seekToSentence(at)
                    controller.play()
                    true
                } else target != null && PlaybackIntents.startFromReader(
                    appContext,
                    PlaybackIntents.playSentence(appContext, book.id, target.chapterIndex, target.sid, target.startMs)
                )
            },
            originalEpub = originalEpubSource(storage, book.bundleDir, manifest),
            onFindInBook = { showFindInBook = true },
            modifier = Modifier.weight(1f).fillMaxWidth()
        )
        if (showTextOptions) TextOptionsSheet(textOptions) { showTextOptions = false }
        if (!pdfVisible) {
            val fraction = liveFractionOf(unrendered.liveSid, sentences)
            Text(
                text = when {
                    playback.preparing -> "Preparing live voice..."
                    fraction != null -> "Live voice, not saved - ${(fraction * 100).toInt()}%"
                    else -> "Live voice, not saved"
                },
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            ReaderTransport(playback, Modifier.align(Alignment.CenterHorizontally))
        }
        if (!pdfVisible && manifest?.type != "epub") ModeSwitcherRow(
            // The row shows what is happening: live voice running means read + listen.
            mode = if (liveHere && playerState.isPlaying) ReaderMode.ReadListen else ReaderMode.Read,
            // ST7-fix: the Listen buttons start the live voice (the reader
            // stays put: this screen IS read + listen for streams).
            onMode = { mode ->
                if (mode == ReaderMode.Listen || mode == ReaderMode.ReadListen) {
                    playLive()
                } else {
                    modeStore.rememberBookMode(book.id, ReaderMode.Read)
                    if (playingLiveHere) controller.pause()
                }
            },
            listenEnabled = true,
            listenHint = "Live voice, not saved"
        )
    }
}

@Composable
private fun UnrenderedLoading(
    onBack: () -> Unit,
    secs: Int,
    modifier: Modifier = Modifier
) {
    ReaderScreen(
        state = ReaderState(isTextLoading = true),
        onBack = onBack,
        modifier = modifier,
        loadingText = "Loading book… ${secs}s"
    )
}

/**
 * OPEN3: the guarded book load failed (stalled read or a rogue throw).
 * Same shape as the hub's gate error: the named reason, Retry, Back.
 */
@Composable
private fun UnrenderedLoadError(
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
        Text(text = message, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRetry) { Text("Retry") }
        TextButton(onClick = onBack) { Text("Back") }
    }
}
