package app.auloud.player.reader

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import app.auloud.player.R
import android.graphics.Bitmap
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Manifest
import app.auloud.player.bundle.PageMark
import app.auloud.player.playback.PdfSpeaking
import app.auloud.player.storage.BundleStorage
import app.auloud.player.ui.Button
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

data class OriginalPdfSource(val storage: BundleStorage, val path: String, val viewportId: String? = null, val title: String = "")

internal fun originalPdfSource(storage: BundleStorage, bundleDir: String, manifest: Manifest?): OriginalPdfSource? {
    if (manifest?.type != "pdf") return null
    val relative = manifest.source?.file ?: return null
    return BundleValidator.safeJoin(bundleDir, relative)?.let { OriginalPdfSource(storage, it, "book:${manifest.id}:${manifest.source?.sha256}", manifest.title) }
}

internal fun audioPdfPage(chapter: ChapterText?, positionMs: Long, sid: Int?, legacyPages: List<PageMark> = emptyList()): Int? {
    val marks = chapter?.pages.orEmpty().ifEmpty { legacyPages }
    return marks.lastOrNull { it.startMs <= positionMs }?.page
        ?: sid?.let { current -> chapter?.blocks?.firstNotNullOfOrNull { block ->
            block.sentences.firstOrNull { it.sid == current }?.page
        } }
}

data class PdfPassage(val text: String, val offset: Int) {
    internal var selection: PdfSelection? = null
        private set

    internal constructor(map: PdfSelection, offset: Int) : this(map.text, offset) {
        selection = map
    }
}

internal data class PdfSpeechTarget(val chapterIndex: Int, val sid: Int, val startMs: Long?)

/** Clip to the actual page image, including pan, crop and a partial top sheet. */
internal fun PdfFrame.firstVisibleOffset(map: PdfSelection, width: Int, height: Int): Int? {
    val start = page(Offset(maxOf(0, origin.x).toFloat(), maxOf(0, origin.y).toFloat())) ?: return null
    val end = page(Offset(
        minOf(width, origin.x + size.width) - .01f,
        minOf(height, origin.y + size.height) - .01f
    )) ?: return null
    return map.firstVisibleOffset(start.x, start.y, end.x, end.y)
}

internal suspend fun pdfSpeechTarget(
    page: Int,
    currentIndex: Int,
    current: ChapterText?,
    chapterCount: Int,
    selected: PdfPassage? = null,
    hint: Int? = null,
    load: suspend (Int) -> ChapterText?
): PdfSpeechTarget? {
    fun find(index: Int, chapter: ChapterText?): PdfSpeechTarget? {
        val sentences = chapter?.blocks?.flatMap { block -> block.sentences.filter { it.page == page } }
            ?.takeIf { it.isNotEmpty() } ?: return null
        val target = if (selected == null) sentences.first() else {
            val (text, offset) = selected
            if (offset !in text.indices || text[offset].isWhitespace()) return null
            val pageText = sentences.joinToString(" ") { it.text }
            val passage = selected.selection?.sentence(offset) ?: text.indices
            var at = pdfTextOffset(text, passage, offset, pageText) ?: return null
            sentences.firstOrNull { sentence ->
                at -= sentence.text.length + 1
                at < 0
            } ?: return null
        }
        return PdfSpeechTarget(index, target.sid, target.startMs)
    }
    find(currentIndex, current)?.let { return it }
    // Device imports use page ranges. Check that hint against the actual sentences
    // before falling back to an ordered scan for other bundle layouts.
    val candidate = hint?.takeIf { it in 0 until chapterCount && (it != currentIndex || current == null) }
    if (candidate != null) find(candidate, load(candidate))?.let { return it }
    for (index in 0 until chapterCount) {
        if (index == candidate || (index == currentIndex && current != null)) continue
        val chapter = load(index) ?: continue
        find(index, chapter)?.let { return it }
        val firstPage = chapter.blocks.firstNotNullOfOrNull { block ->
            block.sentences.firstNotNullOfOrNull { it.page }
        }
        if (firstPage != null && firstPage > page) break
    }
    return null
}


@Composable
internal fun OriginalPdfView(
    source: OriginalPdfSource,
    audioPage: Int?,
    onManualPage: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    onFrame: ((Int, Bitmap) -> Unit)? = null,
    initialPage: Int = 1,
    onOpenFailure: (() -> Unit)? = null,
    playing: Boolean = false,
    readPage: (suspend (Int, PdfPassage?) -> Boolean)? = null,
    speaking: PdfSpeaking? = null,
    onPreviewRead: (suspend (page: Int, count: Int, passage: PdfPassage) -> Boolean)? = null,
    onCacheSample: ((Long) -> Unit)? = null,
    onViewportDrawn: ((PdfViewport) -> Unit)? = null,
    onExit: (() -> Unit)? = null,
    word: app.auloud.player.tts.StreamTextRange? = null,
    onChapters: (() -> Unit)? = null,
    onGenerate: (() -> Unit)? = null,
    playback: ReaderPlayback? = null,
    chapterPage: Int? = null,
    onChapterPageShown: () -> Unit = {}
) {
    val context = LocalContext.current.applicationContext
    key(source) {
        val targetAudioPage = speaking?.page ?: audioPage
        val prefs = remember { context.getSharedPreferences("pdf-viewports", Context.MODE_PRIVATE) }
        val pages = remember {
            PdfPages(PdfViewport.restore(
                source.viewportId?.let { prefs.getString(it, null) },
                initialPage.takeIf { onOpenFailure != null || it != 1 }, targetAudioPage
            ))
        }
        val selections = rememberPdfSelections(source)
        val speechCache = remember { PdfSpeechCache() }
        val reportFrame by rememberUpdatedState(onFrame)
        val reportCache by rememberUpdatedState(onCacheSample)
        val reportViewport by rememberUpdatedState(onViewportDrawn)
        val reportFailure by rememberUpdatedState(onOpenFailure)
        val manual by rememberUpdatedState(onManualPage)
        fun save() {
            val id = source.viewportId ?: return
            val shown = pages.lastGood?.first ?: return
            prefs.edit().putString(id, shown.encode()).apply()
        }
        DisposableEffect(Unit) {
            onDispose {
                save()
                speechCache.clear()
            }
        }
        LaunchedEffect(Unit) {
            snapshotFlow { pages.lastGood?.first }.collectLatest {
                delay(250)
                save()
            }
        }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle) {
            try {
                // The media service can continue across pages with the screen off.
                // Close the native renderer until there is a visible reader again.
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    pages.render(context, source)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                pages.error = if (error is SecurityException) "This PDF is protected or access was lost."
                    else "Cannot open this PDF. It may be damaged or unavailable."
            } catch (_: OutOfMemoryError) {
                pages.error = "Not enough memory to display this page."
            }
        }
        LaunchedEffect(pages.error) {
            if (pages.error != null && pages.lastGood == null) reportFailure?.invoke()
        }
        LaunchedEffect(Unit) {
            for ((shown, sheet) in pages.drawn) {
                if (shown.page != pages.view.page || pages.requests().firstOrNull()?.let(pages::sheet) !== sheet) continue
                val prior = pages.lastGood
                pages.lastGood = shown to sheet
                if (prior?.first != shown) reportViewport?.invoke(shown)
                if (prior == null || prior.second !== sheet || prior.first.page != shown.page) {
                    reportCache?.invoke(pages.cacheBytes)
                    reportFrame?.invoke(shown.page, sheet.bitmap)
                }
                if (prior == null || prior.first.page != shown.page || prior.first.following != shown.following) {
                    manual(if (shown.following) null else shown.page)
                }
            }
        }
        fun move(view: PdfViewport) {
            pages.error = null
            pages.navigation++
            pages.view = view
        }
        var pick by remember(pages.view.page, pages.error) { mutableStateOf<PdfPick?>(null) }
        val pickedSelection = pick?.selection
        LaunchedEffect(pick?.press?.page, pickedSelection) {
            val page = pick?.press?.page
            if (page != null && pickedSelection != null) {
                speechCache.put(page, pickedSelection)
            }
        }
        val extractPage = pdfSpeechExtractionPage(
            speaking = speaking,
            count = pages.count,
            following = pages.view.following,
            visiblePages = pages.requests().map { it.page }
        )
        LaunchedEffect(lifecycle, extractPage) {
            val page = extractPage ?: return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                speechCache.load(page, selections::page)
            }
        }
        // Let the first bitmap win. Only prepare the pages that survive a quick fling.
        LaunchedEffect(lifecycle, selections) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { pdfWarmPages(pages.visibleFrames().keys, pages.count) }.collectLatest { visible ->
                    delay(90)
                    visible.forEach { selections.warm(it) }
                }
            }
        }
        val selection = speaking?.let { speechCache.get(it.page) }
        val sentence = remember(speaking, selection) {
            if (speaking != null && selection != null) resolvePdfSpeakingRange(speaking, selection) else null
        }
        val sentenceBoxes = remember(selection, sentence) {
            if (selection != null && sentence != null) selection.boxes(sentence) else emptyList()
        }
        val speechHighlight = remember(speaking, selection, sentence, word) {
            if (speaking != null && selection != null && sentence != null) {
                val range = pdfWordRange(speaking, selection, sentence, word)
                val focus = if (range == sentence) emptyList() else selection.boxes(range)
                if (focus.isEmpty()) PdfSpeechHighlight(speaking.page, sentenceBoxes)
                else PdfSpeechHighlight(speaking.page, focus, sentenceBoxes)
            } else null
        }
        // A service start returns before the previous page's last callback disappears.
        // Hold the chosen viewport until the new page is audible or the request expires.
        var requestedPage by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(requestedPage, targetAudioPage) {
            if (requestedPage == null) return@LaunchedEffect
            if (requestedPage != targetAudioPage) delay(8_000)
            requestedPage = null
        }
        val canFollow = pages.view.following && pick == null && requestedPage == null
        val currentPageHeight = pages.height(pages.view.page)
        val targetPageHeight = targetAudioPage?.let { pages.height(it) } ?: 0f
        LaunchedEffect(
            canFollow,
            targetAudioPage,
            speechHighlight,
            pages.count,
            pages.pane,
            pages.view.zoom,
            pages.view.crop,
            pages.view.paged,
            currentPageHeight,
            targetPageHeight
        ) {
            if (!canFollow || targetAudioPage == null || pages.count <= 0) return@LaunchedEffect
            val target = targetAudioPage.coerceIn(1, pages.count)
            val boxes = speechHighlight?.takeIf { it.page == target }?.boxes.orEmpty()
            val next = followPdfSpeechViewport(
                view = pages.view,
                targetPage = target,
                boxes = boxes,
                paneWidth = pages.pane.width,
                paneHeight = pages.pane.height,
                count = pages.count,
                pageHeight = pages::height
            )
            if (next != null) move(next)
        }
        fun resumeFollow() {
            requestedPage = null
            val resumed = pages.view.copy(following = true)
            val target = targetAudioPage?.takeIf { pages.count > 0 }?.coerceIn(1, pages.count)
            val boxes = speechHighlight?.takeIf { it.page == target }?.boxes.orEmpty()
            val next = if (target != null) {
                followPdfSpeechViewport(
                    view = resumed,
                    targetPage = target,
                    boxes = boxes,
                    paneWidth = pages.pane.width,
                    paneHeight = pages.pane.height,
                    count = pages.count,
                    pageHeight = pages::height
                )
            } else null
            move(next ?: resumed)
        }
        var controls by remember { mutableStateOf(true) }
        val marks = rememberPdfMarks(source)
        var searching by remember { mutableStateOf(false) }
        var found by remember { mutableStateOf<PdfPick?>(null) }
        var back by remember { mutableStateOf<PdfViewport?>(null) }
        val scope = rememberCoroutineScope()
        var locating by remember { mutableStateOf(false) }
        var unavailable by remember { mutableStateOf<Int?>(null) }
        fun browse(view: PdfViewport) = move(view.copy(following = false))
        fun jump(number: Int) {
            back = pages.lastGood?.first
            browse(pages.view.at(number))
        }
        LaunchedEffect(chapterPage, pages.count) {
            if (chapterPage != null && pages.count > 0) {
                if (chapterPage in 1..pages.count) {
                    pick = null
                    jump(chapterPage)
                }
                onChapterPageShown()
            }
        }
        fun followRequest(page: Int) {
            requestedPage = page
            unavailable = null
            val current = pages.view
            move((if (page == current.page) current else current.at(page)).copy(following = true))
        }
        marks.Dialogs(source, pages.count) { page ->
            if (page in 1..pages.count) {
                pick = null
                jump(page)
            }
        }
        LaunchedEffect(found, pages.view.page) {
            val hit = found ?: return@LaunchedEffect
            if (hit.press.page == pages.view.page) pick = hit
            found = null
        }
        val pickRead: (suspend (Int, PdfPassage?) -> Boolean)? = when {
            onPreviewRead != null -> { page, passage ->
                val count = pages.count
                if (passage == null || count <= 0) false
                else {
                    passage.selection?.let { speechCache.put(page, it) }
                    onPreviewRead(page, count, passage)
                }
            }
            readPage != null -> { page, passage ->
                passage?.selection?.let { speechCache.put(page, it) }
                readPage(page, passage)
            }
            else -> null
        }
        fun streamVisible() {
            val read = pickRead ?: return
            if (locating) return
            val frames = pages.visibleFrames()
            val pane = pages.pane
            val shown = pages.view
            locating = true
            scope.launch {
                try {
                    for ((number, frame) in frames) {
                        val map = speechCache.load(number, selections::page) ?: continue
                        val offset = frame.firstVisibleOffset(map, pane.width, pane.height) ?: continue
                        if (pages.view != shown) return@launch
                        if (read(number, PdfPassage(map, offset))) {
                            unavailable = null
                            requestedPage = number
                            move(shown.copy(following = true))
                            return@launch
                        }
                        break
                    }
                    unavailable = shown.page
                } finally {
                    locating = false
                }
            }
        }
        if (searching) {
            PdfPageSearchDialog(
                source, pages.count, pages.view.page,
                onJump = { page, selection, range ->
                    val boxes = selection.boxes(range)
                    back = pages.lastGood?.first
                    val prior = pages.view
                    val inset = prior.crop / 100f
                    val clipped = boxes.any { it.left < inset || it.right > 1f - inset ||
                        it.top < inset || it.bottom > 1f - inset }
                    val target = prior.at(page).copy(following = true, crop = if (clipped) 0 else prior.crop)
                    browse(followPdfSpeechViewport(
                        target, page, boxes, pages.pane.width, pages.pane.height, pages.count, pages::height
                    ) ?: target)
                    found = PdfPick(PdfPress(page, Offset.Zero), selection).also {
                        it.selection = selection
                        it.range = range
                        it.message = ""
                    }
                },
                onPlay = if (pickRead == null) null else { page, passage ->
                    val started = pickRead(page, passage)
                    if (started) {
                        pick = null
                        followRequest(page)
                    }
                    started
                },
                onDismiss = { searching = false }
            )
        }
        Column(modifier.fillMaxSize()) {
            val view = pages.view
            val last = pages.lastGood
            if (pages.error != null) {
                Text(pages.error.orEmpty())
                if (last != null) Row {
                    TextButton(onClick = { move(view); pages.retry++ }) { Text("Retry page") }
                    TextButton(onClick = { browse(last.first) }) { Text("Stay here") }
                }
            }
            var menu by remember { mutableStateOf<PdfMenu?>(null) }
            var goTo by remember { mutableStateOf(false) }
            if (goTo) PdfJumpDialog(view.page, pages.count, ::jump) { goTo = false }
            if (controls && pages.count > 0) {
                Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onSurface) {
                    Column {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (onExit != null) PdfIcon(R.drawable.ic_arrow_back, "Back", onExit)
                            Spacer(Modifier.weight(1f))
                            if (pick == null && playback == null && (readPage != null || onPreviewRead != null)) {
                                IconButton(enabled = !locating && last?.first?.page == view.page && pages.error == null,
                                    onClick = ::streamVisible) {
                                    if (locating) CircularProgressIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.primary)
                                    else Icon(painterResource(R.drawable.ic_headphones), "Read from here")
                                }
                            }
                            IconButton(onClick = { searching = true }) { Icon(Icons.Default.Search, "Search PDF") }
                            PdfIcon(R.drawable.ic_format_list_bulleted, "Contents and marks", marks::show)
                            Box {
                                PdfIcon(R.drawable.ic_settings, "Reading settings", { menu = PdfMenu.View })
                                PdfPopup(menu == PdfMenu.View, { menu = null }) {
                                    PdfItem("Scroll mode    " + if (view.paged) "Horizontal" else "Vertical") {
                                        menu = PdfMenu.Direction
                                    }
                                    val color = if (view.night && view.paper == PdfPaper.Default) "Night" else view.paper.label
                                    PdfItem("Color mode    $color") { menu = PdfMenu.Colors }
                                    PdfItem("Crop margins ${view.crop}%") { move(view.copy(crop = (view.crop + 5) % 25)) }
                                    PdfItem("Zoom in", view.zoom < 5) { move(view.copy(zoom = (view.zoom + .5f).coerceAtMost(5f))); menu = null }
                                    PdfItem("Zoom out", view.zoom > 1) { move(view.copy(zoom = (view.zoom - .5f).coerceAtLeast(1f))); menu = null }
                                    PdfItem("Fit width") { move(view.copy(zoom = 1f, x = .5f)); menu = null }
                                }
                                PdfPopup(menu == PdfMenu.Direction, { menu = null }) {
                                    PdfItem("Vertical") { move(view.copy(paged = false)); menu = null }
                                    PdfItem("Horizontal") { move(view.copy(paged = true)); menu = null }
                                }
                                PdfPopup(menu == PdfMenu.Colors, { menu = null }) {
                                    PdfItem("Day") { move(view.copy(night = false, paper = PdfPaper.Default)); menu = null }
                                    PdfItem("Night") { move(view.copy(night = true, paper = PdfPaper.Default)); menu = null }
                                    PdfPaper.entries.drop(1).forEach { paper ->
                                        PdfItem(paper.label) { move(view.copy(night = paper.dark, paper = paper)); menu = null }
                                    }
                                }
                            }
                            Box {
                                PdfIcon(R.drawable.ic_more_vert, "More options", { menu = PdfMenu.More })
                                PdfPopup(menu == PdfMenu.More, { menu = null }) {
                                    PdfItem("Bookmark page") { menu = null; marks.bookmark(view.page) }
                                    if (onChapters != null) PdfItem("Chapters") { menu = null; onChapters() }
                                    PdfItem("Go to page") { menu = null; goTo = true }
                                    if (onGenerate != null) PdfItem("Generate audiobook") { menu = null; onGenerate() }
                                    PdfItem("Hide controls") { menu = null; controls = false }
                                }
                            }
                        }
                        Text(source.title.ifBlank { "PDF" }, Modifier.padding(start = 24.dp, end = 24.dp, bottom = 10.dp),
                            fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (unavailable == view.page) Text("No readable passage here. Try selecting a sentence.")
            val visibleMarks = marks.visible(pages.visibleFrames().keys.toList())
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                PdfCanvas(pages, selections, Modifier.fillMaxSize(), {
                    if (pick != null) pick = null else controls = !controls
                }, pick, speechHighlight, visibleMarks, { press ->
                    pages.view = pages.view.copy(following = false)
                    val previous = pick?.takeIf { it.press.page == press.page }?.selection
                        ?: speechCache.get(press.page) ?: selections.cached(press.page)
                    pick = PdfPick(press, previous)
                }) {
                    pages.view = it.copy(following = false)
                }
                pick?.let { PdfHandles(pages, it) }
                val detached = !view.following && pick == null
                if (detached && (targetAudioPage != null || pickRead != null || playing)) {
                    Surface(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shadowElevation = 4.dp
                    ) {
                        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (shouldShowPdfBackToNow(view.following, targetAudioPage, pick != null)) {
                                TextButton(onClick = ::resumeFollow) { Text("Back to now") }
                            }
                            if (pickRead != null) {
                                Button(enabled = !locating, onClick = ::streamVisible) {
                                    Text(if (locating) "Finding text?" else "Stream from here")
                                }
                            }
                        }
                    }
                }
                if (pages.error == null && pages.requests().firstOrNull()?.let(pages::sheet) == null) {
                    CircularProgressIndicator()
                }
                pick?.let { selected ->
                    PdfPickBar(pages, selections, selected, pickRead, marks::addSelection) { started ->
                        pick = null
                        if (started) followRequest(selected.press.page)
                    }
                }
            }
            // Reserve space outside the measured page so speech follow and handles use the visible bounds.
            if (playback != null) {
                var confirmPosition by remember(view.page) { mutableStateOf(false) }
                ReaderTransport(playback, Modifier.align(Alignment.CenterHorizontally)) {
                    when {
                        playback.playing || view.following || pickRead == null -> playback.toggle()
                        targetAudioPage == null -> streamVisible()
                        else -> confirmPosition = true
                    }
                }
                if (confirmPosition) {
                    AlertDialog(
                        onDismissRequest = { confirmPosition = false },
                        title = { Text("Start reading from here?") },
                        text = { Text("You moved to page ${view.page}. Your listening position is on page $targetAudioPage.") },
                        confirmButton = {
                            Button(onClick = {
                                confirmPosition = false
                                streamVisible()
                            }) { Text("Stream from here") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                confirmPosition = false
                                resumeFollow()
                                if (!playback.playing) playback.toggle()
                            }) { Text("Resume where I left off") }
                        }
                    )
                }
            }
            if (controls && pages.count > 0) {
                back?.let { previous ->
                    TextButton(onClick = { pick = null; browse(previous.copy(night = view.night, paper = view.paper)); back = null }) {
                        Text("Back to page ${previous.page}")
                    }
                }
                PdfNavigation(view, pages.count, ::jump, { goTo = true }) { browse(view.at(it)) }
            }
        }
    }
}

private enum class PdfMenu { View, Colors, Direction, More }

@Composable
private fun PdfIcon(icon: Int, label: String, action: () -> Unit, enabled: Boolean = true) {
    IconButton(onClick = action, enabled = enabled) { Icon(painterResource(icon), label) }
}

@Composable
private fun PdfPopup(open: Boolean, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = dismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, content = content)
}

@Composable
private fun PdfItem(label: String, enabled: Boolean = true, action: () -> Unit) {
    DropdownMenuItem(text = { Text(label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .45f)) },
        enabled = enabled, onClick = action)
}

@Composable
private fun PdfNavigation(view: PdfViewport, count: Int, jump: (Int) -> Unit, goTo: () -> Unit, step: (Int) -> Unit) {
    var scrub by remember(view.page) { mutableStateOf<Float?>(null) }
    Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PdfIcon(R.drawable.ic_skip_previous, "Previous page", { step(view.page - 1) }, view.page > 1)
                Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClick = goTo), contentAlignment = Alignment.Center) {
                    Text("${scrub?.roundToInt() ?: view.page} of $count", fontSize = 15.sp)
                }
                PdfIcon(R.drawable.ic_skip_next, "Next page", { step(view.page + 1) }, view.page < count)
            }
            if (count > 1) Slider(
                value = scrub ?: view.page.toFloat(),
                onValueChange = { scrub = it },
                onValueChangeFinished = { scrub?.let { jump(it.roundToInt()) }; scrub = null },
                valueRange = 1f..count.toFloat(),
                modifier = Modifier.padding(horizontal = 12.dp).semantics { contentDescription = "Page scrubber" }
            )
        }
    }
}

@Composable
private fun PdfJumpDialog(page: Int, count: Int, jump: (Int) -> Unit, dismiss: () -> Unit) {
    var number by remember { mutableStateOf(page.toString()) }
    val destination = number.toIntOrNull() ?: 0
    AlertDialog(onDismissRequest = dismiss, title = { Text("Go to page") }, text = {
        OutlinedTextField(value = number, onValueChange = { if (it.length <= 9 && it.all(Char::isDigit)) number = it },
            label = { Text("Page (1-$count)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }, confirmButton = {
        TextButton(enabled = destination in 1..count, onClick = { dismiss(); jump(destination) }) { Text("Go") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}

@Composable
internal fun PdfOutlineList(source: OriginalPdfSource, count: Int, jump: (Int) -> Unit) {
    val context = LocalContext.current.applicationContext
    var sections by remember { mutableStateOf<List<PdfSection>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(source) {
        try {
            sections = withContext(Dispatchers.IO) { pdfOutline(context, source) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } catch (_: OutOfMemoryError) {
            failed = true
        }
    }
    when {
        failed -> Text("Cannot open the outline.")
        sections == null -> CircularProgressIndicator()
        sections.isNullOrEmpty() -> Text("No page links in this PDF outline.")
        else -> LazyColumn(Modifier.fillMaxSize()) {
            items(sections.orEmpty()) { section ->
                TextButton(onClick = { jump(section.page.coerceIn(1, count)) }) {
                    Text("${section.title} ? ${section.page}")
                }
            }
        }
    }
}
