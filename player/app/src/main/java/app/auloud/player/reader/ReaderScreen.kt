package app.auloud.player.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import app.auloud.player.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import app.auloud.player.ui.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import app.auloud.player.ui.theme.CueTextStyle
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.auloud.player.R
import app.auloud.player.data.ReaderMark
import app.auloud.player.playback.TransientNotice
import app.auloud.player.tts.StreamTextRange
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.ui.EmptyState
import app.auloud.player.ui.theme.ReaderColors
import app.auloud.player.ui.theme.ReaderTextStyle
import app.auloud.player.ui.theme.auloudColorScheme
import app.auloud.player.ui.theme.readerColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.auloud.player.bundle.Block
import app.auloud.player.bundle.Manifest
import kotlin.math.roundToInt

internal fun originalOmissionNotice(manifest: Manifest?): String? {
    if (manifest?.source?.omitted != true) return null
    return "Original ${manifest.type.uppercase()} unavailable. " +
        "The source file was omitted and cannot be verified."
}

/**
 * RA4: chapter rendering on the RA0 pattern (D-027).
 *
 * One [LazyColumn] item per block, keyed by block id. A paragraph is one
 * [Text] with an [AnnotatedString]: italic/bold spans applied, the current
 * sentence given a background span. The highlight sid reaches each item as
 * a stable [State] read only inside `derivedStateOf`, so a sentence change
 * recomposes just the blocks whose highlight flips. Sentence ranges come
 * from [layoutParagraph] (pure, JVM-tested).
 *
 * Blocks: headings (level 1 = headline, deeper = title), paras and quotes
 * (quotes indented), breaks (divider). Scroll position, tap-to-jump and
 * mode chrome arrive in RA5-RA7; this screen only renders [state].
 *
 * IN9: `para` and `quote` sentences with the reserved `dialogue` speaker
 * draw in the reader palette `dialogue` color when [dialogueMarking] is on
 * (headings keep the headline style); 1.x books have no dialogue speakers.
 *
 * [fontSize] defaults to medium; RA10 wires it to the settings screen.
 */
enum class ReaderFontSize {
    Small,
    Medium,
    Large,
    ExtraLarge
}

/** RD6a: reader line height as a multiple of the font size (DESIGN.md: 1.6 default). */
enum class ReaderLineSpacing(val multiplier: Float) {
    Compact(1.4f),
    Normal(1.6f),
    Relaxed(1.8f)
}

@Composable
fun ReaderScreen(
    state: ReaderState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** RD5c: false when the host screen already draws the app bar (book screen, Read along). */
    showTopBar: Boolean = true,
    fontSize: ReaderFontSize = ReaderFontSize.Medium,
    onUserScroll: () -> Unit = {},
    onBackToNow: () -> Unit = {},
    onSentenceTap: (Int) -> Unit = {},
    onTopVisibleSentence: (Int) -> Unit = {},
    onOpenChapters: () -> Unit = {},
    onConfirmTapJump: () -> Unit = {},
    onDismissTapJump: () -> Unit = {},
    /**
     * Reader menu (unrendered books): the trailing top-right dropdown with
     * Chapters, Render and Listen entries. Null hides the menu and keeps
     * the left Chapters button, so existing callers render exactly as
     * before (the timed reader passes neither).
     */
    onOpenRender: (() -> Unit)? = null,
    onSpeak: (() -> Unit)? = null,
    /**
     * Read-mode chapter stepping (null hides both buttons, so every
     * existing caller renders exactly as before). The flags disable the
     * buttons at the book ends; stepping itself stays a host decision
     * (controller seek for timed books, ViewModel jump for untimed ones).
     */
    onPreviousChapter: (() -> Unit)? = null,
    onNextChapter: (() -> Unit)? = null,
    canGoPrevious: Boolean = true,
    canGoNext: Boolean = true,
    /**
     * Loading phase line under the spinner (null shows the spinner
     * alone). Names where a stuck open waits, so a frozen screen still
     * tells which step never finished.
     */
    loadingText: String? = null,
    /**
     * Retry a failed chapter load (shown only for chapters still
     * importing; every other failure is terminal for the chapter).
     */
    onRetryChapter: (() -> Unit)? = null,
    /**
     * IN9: dialogue marking (dialogue sentences in the brass accent).
     * Defaults to on; 1.x books carry no `dialogue` speakers so they render
     * exactly as before either way.
     */
    dialogueMarking: Boolean = true,
    /** RD6a: line spacing and the sepia page (reader area only). */
    lineSpacing: ReaderLineSpacing = ReaderLineSpacing.Normal,
    sepia: Boolean = false,
    /** RD6b: shows the "Text options" app bar action when set. */
    onOpenTextOptions: (() -> Unit)? = null,
    /** RD6e: show speaker names next to dialogue (only chapters with named speakers have any). */
    speakerNames: Boolean = true,
    paged: Boolean = false,
    pageBookId: String? = null,
    onOpenMarkedChapter: ((Int) -> Unit)? = null,
    originalPdf: OriginalPdfSource? = null,
    onReadPdfPage: (suspend (Int, PdfPassage?) -> Boolean)? = null,
    originalEpub: OriginalEpubSource? = null,
    originalNotice: String? = null,
    onFindInBook: (() -> Unit)? = null,
    onPdfVisibility: (Boolean) -> Unit = {},
    pdfPlayback: PdfPlayback? = null
) {
    var showingOriginal by remember(originalPdf, originalEpub) { mutableStateOf(originalPdf != null) }
    val pdfVisible = showingOriginal && originalPdf != null
    LaunchedEffect(pdfVisible) { onPdfVisibility(pdfVisible) }
    var manualPdfPage by remember(originalPdf) { mutableStateOf<Int?>(null) }
    val marks = pageBookId?.let { rememberReaderMarks(it) }
    val savedMarks = marks?.saved?.collectAsState(emptyList())?.value.orEmpty()
    val chapter = state.chapter
    val chapterSentences = remember(chapter) { chapter?.sentencesInOrder().orEmpty() }
    var chapterMarks by remember(chapter) { mutableStateOf(emptyList<ReaderMark>()) }
    LaunchedEffect(chapter, savedMarks) {
        chapterMarks = withContext(Dispatchers.Default) {
            savedMarks.filter { it.highlight && it.isForChapter(chapter) && it.matchesText(chapterSentences) }
        }
    }
    var openAnchor by remember(pageBookId, state.chapterIndex) { mutableStateOf<ReaderPageAnchor?>(null) }
    fun returnToText() {
        val page = manualPdfPage
        if (page != null) {
            chapterSentences.firstOrNull { it.page == page }?.let { sentence ->
                onUserScroll()
                openAnchor = ReaderPageAnchor(state.chapterIndex, sentence.sid, 0)
            }
        }
        manualPdfPage = null
        showingOriginal = false
    }
    val backToText = showingOriginal && originalEpub != null
    BackHandler(enabled = backToText, onBack = ::returnToText)
    val pendingMark = marks?.pendingOpen
    LaunchedEffect(pendingMark, chapter) {
        if (pendingMark == null || !pendingMark.isForChapter(chapter)) return@LaunchedEffect
        if (withContext(Dispatchers.Default) { pendingMark.matchesText(chapterSentences) }) {
            onUserScroll()
            openAnchor = ReaderPageAnchor(pendingMark.chapterIndex, pendingMark.startSid, pendingMark.startOffset)
        } else {
            marks.message = "This mark’s text has changed. You can remove it in Saved marks."
        }
        marks.pendingOpen = null
    }
    Column(modifier = modifier.fillMaxSize()) {
        val showMenu = onOpenRender != null || onSpeak != null || onFindInBook != null
        if (showTopBar && !pdfVisible) AuloudTopAppBar(
            title = state.chapter?.title ?: "",
            onBack = { if (backToText) returnToText() else onBack() },
            actions = {
                if (onOpenTextOptions != null && !showingOriginal) {
                    AppBarAction(R.drawable.ic_format_size, "Text options", onOpenTextOptions)
                }
                if (!showMenu) {
                    AppBarAction(R.drawable.ic_format_list_bulleted, "Chapters", onOpenChapters)
                }
                if (onPreviousChapter != null) {
                    AppBarAction(R.drawable.ic_skip_previous, "Previous chapter", onPreviousChapter, enabled = canGoPrevious)
                }
                if (onNextChapter != null) {
                    AppBarAction(R.drawable.ic_skip_next, "Next chapter", onNextChapter, enabled = canGoNext)
                }
                if (showMenu) {
                    ReaderMenu(
                        onOpenChapters = onOpenChapters,
                        onOpenRender = onOpenRender,
                        onSpeak = onSpeak,
                        onFindInBook = onFindInBook
                    )
                }
            }
        )
        if (originalNotice != null) {
            Text(
                originalNotice,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall
            )
        } else if (!pdfVisible && (originalPdf != null || originalEpub != null)) {
            TextButton(onClick = {
                if (showingOriginal) returnToText() else showingOriginal = true
            }, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(when {
                    showingOriginal -> "Text view"
                    originalPdf != null -> "Original PDF"
                    else -> "Original EPUB"
                })
            }
        }
        if (marks != null && !showingOriginal) {
            if (chapter != null) ReaderMarksBar(marks, Modifier.padding(horizontal = 16.dp))
            TransientNotice(message = marks.message, onDismiss = { marks.message = null })
            BackHandler(enabled = marks.selection != null) { marks.cancelSelection() }
            if (marks.showing) {
                val current = chapterSentences.firstOrNull { it.sid == state.currentSid } ?: chapterSentences.firstOrNull()
                val saveCurrent: ((Boolean) -> Unit)? = current?.let { sentence ->
                    { highlight -> marks.saveSentence(state.chapterIndex, chapterSentences, sentence, highlight) }
                }
                ReaderMarksDialog(marks, savedMarks, saveCurrent) { mark ->
                    val sameChapter = mark.chapterIndex == state.chapterIndex
                    if (sameChapter || onOpenMarkedChapter != null) {
                        marks.pendingOpen = mark
                        marks.showing = false
                        if (!sameChapter) onOpenMarkedChapter?.invoke(mark.chapterIndex)
                    }
                }
            }
        }
        when {
            showingOriginal && originalEpub != null -> OriginalEpubView(originalEpub, chapter)
            showingOriginal && originalPdf != null -> {
                val audioPage = audioPdfPage(chapter, state.positionMs, state.currentSid, state.legacyPdfPages)
                val speaking = remember(chapter, state.currentSid, state.isPlaying, audioPage) {
                    chapterPdfSpeaking(chapter, state.currentSid, state.isPlaying)
                        ?.takeIf { audioPage == null || it.page == audioPage }
                }
                OriginalPdfView(
                    originalPdf,
                    audioPage,
                    onManualPage = { manualPdfPage = it },
                    playing = state.isPlaying,
                    onExit = if (showTopBar) onBack else null,
                    onText = ::returnToText,
                    onChapters = onOpenChapters,
                    onGenerate = onOpenRender,
                    playback = pdfPlayback,
                    readPage = onReadPdfPage,
                    speaking = speaking
                )
            }
            state.isTextLoading || (state.chapter == null && state.textError == null) -> {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator()
                    if (loadingText != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(text = loadingText, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            state.textError != null -> {
                if (state.textKind == TextKind.Preparing && onRetryChapter != null) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Preparing chapter… (import still running)",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(16.dp)
                        )
                        TextButton(onClick = onRetryChapter) {
                            Text("Retry")
                        }
                    }
                } else {
                    if (state.textKind == TextKind.PdfForm) {
                        Text(
                            text = "Page-only chapter - listening still works",
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        EmptyState(
                            headline = "This chapter could not be opened",
                            body = "Try another chapter, or remove and add the book again.",
                            actionLabel = "Chapters",
                            onAction = onOpenChapters
                        )
                    }
                }
            }
            else -> {
                // CP3 follow-up: a tap arms the jump; the audio moves only on
                // confirm, so accidental taps never lose the place.
                val tapJumpArmed = state.pendingTapSid != null
                BackHandler(enabled = tapJumpArmed, onBack = onDismissTapJump)
                Box(modifier = Modifier.fillMaxSize()) {
                    // Fresh list state per chapter (scroll, results, visibility).
                    key(state.chapter) {
                        ChapterContent(
                            state = state,
                            fontSize = fontSize,
                            lineSpacing = lineSpacing,
                            sepia = sepia,
                            onUserScroll = onUserScroll,
                            onBackToNow = onBackToNow,
                            onSentenceTap = onSentenceTap,
                            onTopVisibleSentence = onTopVisibleSentence,
                            dialogueMarking = dialogueMarking,
                            speakerNames = speakerNames,
                            paged = paged,
                            pageBookId = pageBookId,
                            openAnchor = openAnchor?.takeIf { it.chapterIndex == state.chapterIndex },
                            onAnchorChange = { openAnchor = it },
                            chapterMarks = chapterMarks.takeIf { it.firstOrNull()?.isForChapter(chapter) == true }.orEmpty(),
                            onMarkPoint = if (marks?.selection != null) {
                                { point -> marks.pick(state.chapterIndex, chapterSentences, point) }
                            } else null,
                            backToNowBottomPadding = if (tapJumpArmed) 88.dp else 16.dp,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    if (tapJumpArmed) {
                        PlayFromHereBar(
                            onJump = onConfirmTapJump,
                            onCancel = onDismissTapJump,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Top-right reader menu (unrendered books): Chapters always, Render and
 * Listen only where the host wires them. Thin UI over host callbacks;
 * nothing to unit-test beyond the callers' wiring.
 */
@Composable
private fun ReaderMenu(
    onOpenChapters: () -> Unit,
    onOpenRender: (() -> Unit)?,
    onSpeak: (() -> Unit)?,
    onFindInBook: (() -> Unit)?,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Menu")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Chapters") },
                leadingIcon = { Icon(Icons.Filled.List, contentDescription = null) },
                onClick = {
                    expanded = false
                    onOpenChapters()
                }
            )
            if (onFindInBook != null) {
                DropdownMenuItem(
                    text = { Text("Find in book") },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    onClick = {
                        expanded = false
                        onFindInBook()
                    }
                )
            }
            if (onOpenRender != null) {
                DropdownMenuItem(
                    text = { Text("Make audio") },
                    leadingIcon = { Icon(Icons.Filled.Build, contentDescription = null) },
                    onClick = {
                        expanded = false
                        onOpenRender()
                    }
                )
            }
            if (onSpeak != null) {
                DropdownMenuItem(
                    text = { Text("Listen") },
                    leadingIcon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                    onClick = {
                        expanded = false
                        onSpeak()
                    }
                )
            }
        }
    }
}

@Composable
internal fun ChapterContent(
    state: ReaderState,
    fontSize: ReaderFontSize,
    lineSpacing: ReaderLineSpacing,
    sepia: Boolean,
    onUserScroll: () -> Unit,
    onBackToNow: () -> Unit,
    onSentenceTap: (Int) -> Unit,
    onTopVisibleSentence: (Int) -> Unit,
    dialogueMarking: Boolean = true,
    speakerNames: Boolean = true,
    paged: Boolean = false,
    pageBookId: String? = null,
    openAnchor: ReaderPageAnchor? = null,
    onAnchorChange: (ReaderPageAnchor?) -> Unit = {},
    chapterMarks: List<ReaderMark> = emptyList(),
    onMarkPoint: ((MarkPoint) -> Unit)? = null,
    backToNowBottomPadding: androidx.compose.ui.unit.Dp = 16.dp,
    modifier: Modifier = Modifier
) {
    val chapter = state.chapter ?: return
    val listState = rememberLazyListState()
    // Timed or not: unrendered sentences have no start_ms, SentenceIndex skips them.
    val locations = remember(chapter) { blockLocations(chapter.blocks) }
    // Stable reference: items read .value only inside derivedStateOf, so the
    // highlight change recomposes just the flipped blocks (RA0 pattern).
    val highlightSid: State<Int?> = rememberUpdatedState(state.currentSid)
    val wordRange = rememberUpdatedState(state.spokenRange)
    val followState: State<FollowState> = rememberUpdatedState(state.follow)
    val following = state.follow == FollowState.Following
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val colors = remember(dark, sepia) { readerColors(dark, sepia) }
    // IN9: dialogue sentences in the brass (secondary) accent (off via the reading
    // setting). 1.x chapters carry no dialogue speakers, so they render
    // exactly as before.
    // Sepia is a light page even in the dark app theme, so it takes the light accent.
    val dialogueColor = colors.dialogue
    val paragraphs = remember(chapter) { mutableMapOf<Int, ComposedParagraph>() }
    val pageFooter = if (paged) 56.dp else 0.dp
    val paragraphBottomPadding = with(LocalDensity.current) { 6.dp.roundToPx() }
    val scope = rememberCoroutineScope()
    fun paragraphAt(index: Int): ComposedParagraph? = chapter.blocks.getOrNull(index)?.let { paragraphs[it.id] }
    val pageBottom = {
        readerPageBottom(listState, paragraphBottomPadding) { item ->
            paragraphAt(item.index)?.textLayout
        }
    }
    val currentPageBottom by rememberUpdatedState(pageBottom)
    val pageClip = if (paged) Modifier.drawWithContent {
        clipRect(bottom = pageBottom().toFloat()) { this@drawWithContent.drawContent() }
    } else Modifier
    val positioning = rememberReaderPosition(
        listState, state, chapter, locations, pageBookId, paged,
        fontSize, lineSpacing, speakerNames, paragraphBottomPadding, ::paragraphAt,
        openAnchor, { onAnchorChange(null) }, onTopVisibleSentence
    )
    var visibleBlocks by remember { mutableStateOf(0..0) }
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.size
        }.collect { (first, count) ->
            visibleBlocks = first until first + count
        }
    }
    // Drag source only: finger drags detach, programmatic auto-scrolls never
    // do, so no flag and no jitter loop.
    val dragDetector = remember(onUserScroll) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.Drag) onUserScroll()
                return Offset.Zero
            }
        }
    }
    // Auto-scroll while following: the current sentence lands in the upper
    // third (sentence line via the text layout for long paragraphs, block
    // top when the block was never laid out). Restarting on follow change
    // cancels an in-flight scroll the moment the user takes over. One
    // collector per follow period (not per sentence): a sentence already
    // comfortably on screen costs no scroll, and a scroll already heading to
    // the identical target is not restarted.
    val followsPage = !paged || state.isPlaying
    LaunchedEffect(listState, chapter, following, paged, positioning, followsPage) {
        if (!following || positioning || !followsPage) return@LaunchedEffect
        fun targetFor(blockIndex: Int, lineTop: Float?): AutoScrollTarget? {
            val info = listState.layoutInfo
            val top = info.visibleItemsInfo.firstOrNull { it.index == blockIndex }?.offset
            return if (paged) pageFollowTarget(blockIndex, top, lineTop, currentPageBottom())
            else autoScrollTarget(blockIndex, top, lineTop, info.viewportSize.height)
        }
        suspend fun moveTo(target: AutoScrollTarget) {
            if (paged) listState.scrollToItem(target.blockIndex, target.offsetPx)
            else listState.animateScrollToItem(target.blockIndex, target.offsetPx)
        }
        // Nothing to measure against before the first layout.
        snapshotFlow { listState.layoutInfo.totalItemsCount > 0 }.first { it }
        var job: Job? = null
        var jobTarget: AutoScrollTarget? = null
        snapshotFlow { highlightSid.value }.collect { sid ->
            val location = sid?.let { locations[it] } ?: return@collect
            val info = listState.layoutInfo
            if (location.blockIndex !in 0 until info.totalItemsCount) return@collect
            val block = chapter.blocks[location.blockIndex]
            val lineTop = paragraphs[block.id]?.lineTop(location.indexInBlock)
            val target = targetFor(location.blockIndex, lineTop) ?: return@collect
            if (job?.isActive == true && !shouldRestartAutoScroll(jobTarget, target)) return@collect
            job?.cancel()
            jobTarget = target
            job = launch {
                moveTo(target)
                if (lineTop != null) return@launch
                // An offscreen paragraph may only be measured after the first scroll.
                val latest = highlightSid.value?.let(locations::get) ?: return@launch
                if (latest.blockIndex != target.blockIndex) return@launch
                val measuredLineTop = paragraphs[block.id]?.lineTop(latest.indexInBlock) ?: return@launch
                val correction = targetFor(latest.blockIndex, measuredLineTop) ?: return@launch
                jobTarget = correction
                moveTo(correction)
            }
        }
    }
    // Read inside derivedStateOf: only the button's visibility change recomposes.
    val showBackToNow by remember(chapter, paged) {
        derivedStateOf {
            val block = highlightSid.value?.let { locations[it]?.blockIndex }
            if (paged) followState.value == FollowState.Detached
            else shouldShowBackToNow(followState.value, block, visibleBlocks)
        }
    }
    // RD6e: cues only when the setting is on and the chapter names speakers; wide window = side column.
    val showCues = speakerNames && remember(chapter) { chapterHasCues(chapter.blocks) }
    val wideCues = LocalConfiguration.current.screenWidthDp >= 600
    // RD6a: text column at most 34 em wide, centered, 24 dp side margins.
    val maxColumn = (34 * fontSize.bodySp).dp + 48.dp
    Box(modifier = modifier.background(colors.background)) {
        LazyColumn(
            state = listState,
            userScrollEnabled = !paged && !positioning,
            modifier = Modifier.align(Alignment.TopCenter)
                .fillMaxHeight()
                .widthIn(max = maxColumn)
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, bottom = pageFooter)
                .then(pageClip)
                .nestedScroll(dragDetector)
        ) {
            items(
                count = chapter.blocks.size,
                key = { itemIndex -> chapter.blocks[itemIndex].id }
            ) { itemIndex ->
                val block = chapter.blocks[itemIndex]
                when (block.type) {
                    "heading" -> HeadingBlock(block = block, fontSize = fontSize, color = colors.onSurface)
                    "para", "quote" -> {
                        val paragraph = remember(block) { ComposedParagraph(layoutParagraph(block)) }
                        DisposableEffect(paragraphs, block.id, paragraph) {
                            paragraphs[block.id] = paragraph
                            onDispose { paragraphs.remove(block.id, paragraph) }
                        }
                        ParagraphBlock(
                            block = block,
                            paragraph = paragraph,
                            highlightSid = highlightSid,
                            spokenRange = wordRange,
                            colors = colors,
                            lineSpacing = lineSpacing,
                            dialogueColor = dialogueColor,
                            dialogueMarking = dialogueMarking,
                            showCues = showCues,
                            wideCues = wideCues,
                            indented = block.type == "quote",
                            fontSize = fontSize,
                            onSentenceTap = onSentenceTap,
                            chapterMarks = chapterMarks,
                            onMarkPoint = onMarkPoint
                        )
                    }
                    else -> BreakBlock()
                }
            }
        }
        if (paged) {
            Row(
                modifier = Modifier.align(Alignment.BottomCenter).height(pageFooter),
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(enabled = !positioning && listState.canScrollBackward, onClick = {
                    onUserScroll()
                    scope.launch {
                        listState.scrollBy(-listState.layoutInfo.viewportEndOffset.toFloat())
                        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull() ?: return@launch
                        val text = paragraphAt(item.index)?.textLayout ?: return@launch
                        val inset = paragraphTextInset(item, text, paragraphBottomPadding)
                        val localY = -item.offset - inset
                        if (localY > 0) {
                            val line = text.getLineForVerticalPosition(localY.toFloat())
                            listState.scrollToItem(item.index, inset + text.getLineTop(line).roundToInt())
                        }
                    }
                }) { Text("Previous page") }
                TextButton(enabled = !positioning && listState.canScrollForward, onClick = {
                    onUserScroll()
                    scope.launch { listState.scrollBy(currentPageBottom().toFloat()) }
                }) { Text("Next page") }
            }
        }
        if (showBackToNow) {
            Button(
                onClick = {
                    onBackToNow()
                    if (paged && !state.isPlaying) {
                        state.currentSid?.let { onAnchorChange(ReaderPageAnchor(state.chapterIndex, it, 0)) }
                    }
                },
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = backToNowBottomPadding + pageFooter)
            ) {
                Text("Back to now")
            }
        }
    }
}

/** RD6c: bottom bar that confirms a tap-to-jump (replaces the old dialog). */
@Composable
internal fun PlayFromHereBar(
    onJump: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = scheme.inverseSurface,
        contentColor = scheme.inverseOnSurface
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Play from here?", modifier = Modifier.weight(1f))
            TextButton(onClick = onJump) { Text("Jump", color = scheme.inversePrimary) }
            TextButton(onClick = onCancel) { Text("Cancel", color = scheme.inversePrimary) }
        }
    }
}

@Composable
private fun HeadingBlock(
    block: Block,
    fontSize: ReaderFontSize,
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    val text = block.sentences.joinToString(separator = "") { it.text }.trim()
    if (text.isEmpty()) return
    Text(
        text = text,
        style = if (block.level == 1) {
            MaterialTheme.typography.headlineSmall
        } else {
            MaterialTheme.typography.titleLarge
        },
        color = color,
        fontSize = (fontSize.bodySp * 1.3f).sp,
        lineHeight = (fontSize.bodySp * 1.3f * 1.3f).sp,
        modifier = modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp)
    )
}

internal class ComposedParagraph(val layout: ParagraphLayout) {
    var textLayout: TextLayoutResult? = null

    fun lineTop(sentenceIndex: Int): Float? {
        val result = textLayout ?: return null
        val offset = layout.sentences.getOrNull(sentenceIndex)?.start ?: return null
        return result.getLineTop(result.getLineForOffset(offset))
    }
}

@Composable
private fun ParagraphBlock(
    block: Block,
    paragraph: ComposedParagraph,
    highlightSid: State<Int?>,
    spokenRange: State<StreamTextRange?>,
    colors: ReaderColors,
    lineSpacing: ReaderLineSpacing,
    dialogueColor: androidx.compose.ui.graphics.Color,
    dialogueMarking: Boolean,
    showCues: Boolean,
    wideCues: Boolean,
    indented: Boolean,
    fontSize: ReaderFontSize,
    onSentenceTap: (Int) -> Unit,
    chapterMarks: List<ReaderMark>,
    onMarkPoint: ((MarkPoint) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val layout = paragraph.layout
    if (layout.text.isBlank()) return
    val savedRanges = remember(chapterMarks, layout) {
        chapterMarks.mapNotNull { markRangeInParagraph(it, layout) }
    }
    val activeSentence by remember(block) {
        derivedStateOf { highlightRangeFor(layout.sentences, highlightSid.value) }
    }
    // IN9: dialogue ranges (empty when the setting is off or the block has
    // no dialogue sentences; 1.x blocks always yield empty).
    val dialogueSpans = remember(block, layout, dialogueMarking) {
        dialogueRanges(block, layout, dialogueMarking)
    }
    val annotated = remember(layout, dialogueSpans, dialogueColor) {
        buildAnnotatedString {
            append(layout.text)
            layout.italics.forEach { range ->
                addStyle(SpanStyle(fontStyle = FontStyle.Italic), range.first, range.last + 1)
            }
            layout.bolds.forEach { range ->
                addStyle(SpanStyle(fontWeight = FontWeight.Bold), range.first, range.last + 1)
            }
            dialogueSpans.forEach { range ->
                addStyle(SpanStyle(color = dialogueColor), range.first, range.last + 1)
            }
        }
    }
    // Stable lambda: a new one per recomposition made Text re-register its layout callback.
    val layoutCallback = remember(paragraph) {
        { result: TextLayoutResult -> paragraph.textLayout = result }
    }
    val cue = if (showCues) blockCue(block) else null
    val paragraphText: @Composable (Modifier) -> Unit = { textModifier -> Text(
        text = annotated,
        style = ReaderTextStyle.copy(
            color = colors.onSurface,
            fontSize = fontSize.bodySp.sp,
            lineHeight = (fontSize.bodySp * lineSpacing.multiplier).sp
        ),
        onTextLayout = layoutCallback,
        modifier = textModifier
            .tapToSentence(layout, { paragraph.textLayout }, onSentenceTap, onMarkPoint)
            .padding(
                start = if (indented) 16.dp else 0.dp,
                bottom = 6.dp
            )
            // Highlight is drawn, not a text span: moving it never re-lays out
            // the paragraph, and only this draw layer invalidates.
            .drawWithCache {
                // textLayout is a plain field. A new layout invalidates saved marks even at the same size.
                var cachedLayout: TextLayoutResult? = null
                var savedRects = emptyList<LineRect>()
                val savedColor = colors.dialogue.copy(alpha = 0.24f)
                val highlightColor = colors.highlight
                val padX = 8.dp.toPx()
                val padY = 4.dp.toPx()
                val corner = CornerRadius(4.dp.toPx())
                onDrawBehind {
                    val result = paragraph.textLayout
                    if (result !== cachedLayout) {
                        cachedLayout = result
                        savedRects = if (result == null) emptyList() else savedMarkRects(result, savedRanges)
                    }
                    for (index in 0 until savedRects.size) {
                        val rect = savedRects[index]
                        drawRoundRect(savedColor, rect.topLeft, rect.size, corner)
                    }
                    val sentence = activeSentence
                    if (sentence != null && result != null) {
                        resolveSpokenHighlight(sentence, spokenRange.value) { start, end ->
                            forEachHighlightLine(result, start, end, padX, padY) { left, top, width, height ->
                                drawRoundRect(highlightColor, Offset(left, top), Size(width, height), corner)
                            }
                        }
                    }
                }
            }
    ) }
    if (!showCues) {
        paragraphText(modifier.fillMaxWidth())
        return
    }
    val cueActive by remember(block) { derivedStateOf { activeSentence != null } }
    val cueColor = if (cueActive) colors.cue else colors.onSurfaceVariant
    if (wideCues) {
        // Top padding centers the 16 sp cue line on the paragraph's first line.
        val topPad = ((fontSize.bodySp * lineSpacing.multiplier - 16f) / 2f).coerceAtLeast(0f).dp
        Row(modifier = modifier.fillMaxWidth()) {
            Box(modifier = Modifier.width(112.dp).padding(top = topPad, end = 8.dp)) {
                if (cue != null) Text(cue, style = CueTextStyle, color = cueColor)
            }
            paragraphText(Modifier.weight(1f))
        }
    } else {
        Column(modifier = modifier.fillMaxWidth()) {
            if (cue != null) Text(cue, style = CueTextStyle, color = cueColor)
            paragraphText(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun BreakBlock(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier = modifier.fillMaxWidth().padding(vertical = 10.dp))
}

/** Tap-to-jump (RA6): tap position to character offset to sentence. */
private fun Modifier.tapToSentence(
    layout: ParagraphLayout,
    layoutResult: () -> TextLayoutResult?,
    onSentenceTap: (Int) -> Unit,
    onMarkPoint: ((MarkPoint) -> Unit)?
): Modifier {
    return pointerInput(layout, onSentenceTap, onMarkPoint) {
        detectTapGestures { position ->
            val result = layoutResult() ?: return@detectTapGestures
            val offset = try {
                result.getOffsetForPosition(position)
            } catch (_: Exception) {
                return@detectTapGestures
            }
            val sid = sidAtOffset(layout.sentences, offset) ?: return@detectTapGestures
            if (onMarkPoint == null) {
                onSentenceTap(sid)
            } else {
                val sentence = layout.sentences.firstOrNull { it.sid == sid } ?: return@detectTapGestures
                val word = result.getWordBoundary(offset.coerceIn(0, layout.text.lastIndex))
                val start = word.start.coerceIn(sentence.start, sentence.end) - sentence.start
                val end = word.end.coerceIn(sentence.start, sentence.end) - sentence.start
                if (start < end) onMarkPoint(MarkPoint(sid, start, end))
            }
        }
    }
}

private val ReaderFontSize.bodySp: Float
    get() = when (this) {
        ReaderFontSize.Small -> 14f
        ReaderFontSize.Medium -> 18f
        ReaderFontSize.Large -> 22f
        ReaderFontSize.ExtraLarge -> 28f
    }

private class LineRect(val topLeft: Offset, val size: Size)

private fun savedMarkRects(result: TextLayoutResult, ranges: List<IntRange>): List<LineRect> {
    if (ranges.isEmpty()) return emptyList()
    val rects = ArrayList<LineRect>(ranges.size)
    for (index in 0 until ranges.size) {
        val range = ranges[index]
        forEachHighlightLine(result, range.first, range.last + 1, 0f, 0f) { left, top, width, height ->
            rects.add(LineRect(Offset(left, top), Size(width, height)))
        }
    }
    return rects
}

/** Visits one padded rect per text line the range covers, clipped to the range ends. */
private inline fun forEachHighlightLine(
    result: TextLayoutResult,
    start: Int,
    end: Int,
    padX: Float,
    padY: Float,
    onLine: (left: Float, top: Float, width: Float, height: Float) -> Unit
) {
    if (end <= start) return
    val firstLine: Int
    val lastLine: Int
    try {
        firstLine = result.getLineForOffset(start)
        lastLine = result.getLineForOffset(end - 1)
    } catch (_: Exception) {
        return
    }
    for (line in firstLine..lastLine) {
        val left: Float
        val top: Float
        val width: Float
        val height: Float
        try {
            val a = if (line == firstLine) result.getHorizontalPosition(start, true) else result.getLineLeft(line)
            val b = if (line == lastLine) result.getHorizontalPosition(end, true) else result.getLineRight(line)
            left = minOf(a, b) - padX
            top = result.getLineTop(line) - padY
            width = maxOf(a, b) + padX - left
            height = result.getLineBottom(line) + padY - top
        } catch (_: Exception) {
            return
        }
        onLine(left, top, width, height)
    }
}
