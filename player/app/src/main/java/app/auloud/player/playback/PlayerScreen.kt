package app.auloud.player.playback

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import app.auloud.player.BuildConfig
import app.auloud.player.R
import app.auloud.player.battery.BatteryPromptDialog
import app.auloud.player.battery.BatteryPromptLogic
import app.auloud.player.battery.BatterySettingsIntents
import app.auloud.player.battery.PrefsBatteryPromptStore
import app.auloud.player.library.BookCover
import app.auloud.player.library.BookUiModel
import app.auloud.player.reader.ChapterEntry
import app.auloud.player.reader.ChapterListScreen
import app.auloud.player.render.ChapterStaleState
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.AuloudTopAppBar
import coil.compose.AsyncImage

/**
 * WP7: player screen for one book.
 *
 * Owns its [PlaybackController]: on open it starts the WP6 [PlaybackService]
 * with [PlaybackIntents.EXTRA_BOOK_ID] (the service reads the WP4
 * `ProgressEntity` and prepares the book paused at the saved spot -- the
 * screen reuses that input exactly and never computes or writes progress),
 * then connects the controller. [DisposableEffect] releases the controller;
 * the service session survives, so leaving and returning reconnects to the
 * same spot. System back returns to the library (no navigation library).
 *
 * A finished book reopens staying at the end, paused (the service prepares
 * the saved finished spot as-is); Play restarts it from chapter 1 (D-028,
 * decided in RA7).
 *
 * Narrow recompositions for the slow Tab E: [PlayerContent] passes only
 * primitive slices to children, so the 500 ms position ticker recomposes just
 * the seek bar + position text; cover and titles skip while unchanged.
 *
 * Controls stay disabled until the controller connects: pre-connect taps
 * would otherwise vanish silently. Manual verification of play/seek/chapter
 * buttons assumes a connected session (the "Connecting…" row is gone).
 */
@Composable
fun PlayerScreen(
    book: BookUiModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * CP3: chapter navigation (BookScreen supplies the shared chapter list;
     * null = not loaded yet, empty = manifest unreadable). Standalone use
     * keeps the defaults and never shows the list.
     */
    chapters: List<ChapterEntry>? = null,
    showChapters: Boolean = false,
    onOpenChapters: () -> Unit = {},
    onDismissChapters: () -> Unit = {},
    /**
     * VS5: stale chapter-list inputs for complete books (all default to
     * hidden; BookScreen supplies them from its `StaleBookScan`). Delete
     * stays hub-only, so there is no delete callback here.
     */
    staleStateOf: ((Int) -> ChapterStaleState)? = null,
    staleBannerText: String? = null,
    staleCount: Int = 0,
    onRerenderStale: ((Int) -> Unit)? = null,
    onRerenderChapter: ((Int) -> Unit)? = null,
    onOpenVoices: (() -> Unit)? = null,
    extraActions: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val controller = remember(book.id) { PlaybackController(appContext, scope) }
    val state by controller.state.collectAsState()

    // WP8: first-playback battery prompt. Fires once, on the tap that starts
    // playback, and only when the exemption is not already granted (the
    // settings screen reopens the same dialog on demand). Either dialog
    // button marks the store so the auto-dialog never repeats. Playback still
    // starts underneath the dialog.
    //
    // DEVICE-TEST (user on the Tab E): confirm the dialog appears on the
    // first Play tap only, and that "Open settings" lands on a real Samsung
    // battery screen -- dialog-once behavior and Samsung menus cannot be
    // verified without the device.
    val batteryStore = remember(appContext) { PrefsBatteryPromptStore.fromContext(appContext) }
    var showBatteryDialog by remember(book.id) { mutableStateOf(false) }
    // RA8: speed + sleep timer (persisted speed, local timer cycle; the
    // countdown lives in the service, its remaining arrives via state).
    val speedStore = remember(appContext) { PrefsReaderModeStore.fromContext(appContext) }
    var speed by remember(book.id) { mutableStateOf(speedStore.playbackSpeed()) }
    var sleepOption by remember(book.id) { mutableStateOf(SleepOption.Off) }

    // The chapter list screen registers its own BackHandler, which wins while shown.
    BackHandler { onBack() }

    LaunchedEffect(book.id) {
        val intent = PlaybackIntents.serviceIntent(appContext)
            .putExtra(PlaybackIntents.EXTRA_BOOK_ID, book.id)
        if (PlaybackIntents.startFromReader(appContext, intent)) controller.connect() else onBack()
    }
    DisposableEffect(book.id) {
        onDispose { controller.release() }
    }

    PlayerContent(
        book = book,
        state = state,
        onPlayPause = {
            if (!state.isPlaying &&
                BatteryPromptLogic.shouldShowPrompt(
                    batteryStore.wasShown(),
                    BatterySettingsIntents.isExemptionGranted(appContext)
                )
            ) {
                showBatteryDialog = true
            }
            controller.playOrRestart()
        },
        onSeek = controller::seekTo,
        onNext = controller::nextChapter,
        onPrevious = controller::previousChapter,
        speed = speed,
        onSpeed = {
            val next = nextSpeed(speed)
            controller.setSpeed(next)
            speed = next
        },
        sleepRemainingMs = state.sleepRemainingMs,
        onSleep = {
            sleepOption = cycleSleepOption(sleepCycleBase(sleepOption, state.sleepRemainingMs))
            sendSleepOption(appContext, sleepOption)
        },
        onBack = onBack,
        onOpenChapters = onOpenChapters,
        showChapters = showChapters,
        chapters = chapters,
        chapterIndex = state.chapterIndex,
        onChapterJump = {
            controller.seekToChapter(it)
            onDismissChapters()
        },
        onDismissChapters = onDismissChapters,
        onDismissNotice = controller::clearSkipNotice,
        staleStateOf = staleStateOf,
        staleBannerText = staleBannerText,
        staleCount = staleCount,
        onRerenderStale = onRerenderStale,
        onRerenderChapter = onRerenderChapter,
        onOpenVoices = onOpenVoices,
        extraActions = extraActions,
        modifier = modifier
    )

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

@Composable
private fun PlayerContent(
    book: BookUiModel,
    state: PlaybackState,
    onPlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    speed: Float,
    onSpeed: () -> Unit,
    sleepRemainingMs: Long?,
    onSleep: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenChapters: () -> Unit = {},
    showChapters: Boolean = false,
    chapters: List<ChapterEntry>? = null,
    chapterIndex: Int = 0,
    onChapterJump: (Int) -> Unit = {},
    onDismissChapters: () -> Unit = {},
    onDismissNotice: () -> Unit = {},
    staleStateOf: ((Int) -> ChapterStaleState)? = null,
    staleBannerText: String? = null,
    staleCount: Int = 0,
    onRerenderStale: ((Int) -> Unit)? = null,
    onRerenderChapter: ((Int) -> Unit)? = null,
    onOpenVoices: (() -> Unit)? = null,
    extraActions: @Composable () -> Unit = {}
) {
    // CP3: chapter list overlays the player; the controller stays owned by
    // PlayerScreen above, so jumps keep working after dismiss.
    if (showChapters) {
        ChapterListScreen(
            entries = chapters ?: emptyList(),
            currentIndex = chapterIndex,
            onJump = onChapterJump,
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
        return
    }
    // RD5c: same look as the book screen's player (no Read along switch here:
    // the render hub has its own Read button).
    Column(modifier = modifier.fillMaxSize()) {
        AuloudTopAppBar(
            title = book.title,
            onBack = onBack,
            actions = {
                extraActions()
                AppBarAction(R.drawable.ic_format_list_bulleted, "Chapters", onOpenChapters)
            }
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                ListenPane(
                    book = book,
                    state = state,
                    durationsMs = chapters?.map { it.durationMs } ?: emptyList(),
                    compact = false,
                    speed = speed,
                    sleepRemainingMs = sleepRemainingMs,
                    onPrevious = onPrevious,
                    onBack30 = { onSeek(skipTarget(state, -30_000L)) },
                    onPlayPause = onPlayPause,
                    onForward30 = { onSeek(skipTarget(state, 30_000L)) },
                    onNext = onNext,
                    onSpeed = onSpeed,
                    onSleep = onSleep,
                    onOpenVoices = onOpenVoices,
                    onDismissNotice = onDismissNotice
                )
                // WP9: debug-build-only overlay (chapter, positionMs, player state,
                // service-recorded last save time). Gated by the BuildConfig.DEBUG
                // constant so release builds never execute this path. Primitive
                // slices only, so it recomposes independently of the rest.
                //
                // DEVICE-TEST (user on the Tab E): overlay rendering and
                // overlay-matches-audio cannot be verified without the device.
                if (BuildConfig.DEBUG) {
                    DebugOverlay(
                        chapterIndex = state.chapterIndex,
                        chapterCount = state.chapterCount,
                        positionMs = state.positionMs,
                        isPlaying = state.isPlaying,
                        isConnected = state.isConnected,
                        lastSaveWallMs = state.lastSaveWallMs
                    )
                }
            }
        }
    }
}

/** 30 s skip target: clamped at 0, and at the chapter end when it is known. */
internal fun skipTarget(state: PlaybackState, deltaMs: Long): Long {
    val target = state.positionMs + deltaMs
    return if (state.durationMs > 0L) target.coerceIn(0L, state.durationMs) else target.coerceAtLeast(0L)
}

@Composable
internal fun PlayerCover(book: BookUiModel, modifier: Modifier = Modifier) {
    val placeholder = painterResource(R.drawable.ic_book_placeholder)
    if (book.coverPath != null) {
        AsyncImage(
            model = book.coverPath,
            contentDescription = "Cover of ${book.title}",
            modifier = modifier.size(200.dp),
            placeholder = placeholder,
            error = placeholder
        )
    } else {
        // DESIGN.md: a book without a cover gets the generated cover, never a stock icon.
        BookCover(book, modifier.size(width = 150.dp, height = 225.dp))
    }
}
