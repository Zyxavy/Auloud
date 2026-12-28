package app.auloud.player.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PdfSpeechPage
import app.auloud.player.playback.PdfSpeechRequest
import app.auloud.player.playback.PlaybackIntents
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal data class PdfPress(val page: Int, val point: Offset)

internal class PdfPick(val press: PdfPress, val cached: PdfSelection? = null) {
    var message by mutableStateOf("Selecting text…")
    var selection by mutableStateOf<PdfSelection?>(null)
    var range by mutableStateOf(IntRange.EMPTY)
    val boxes by derivedStateOf { selection?.boxes(range).orEmpty() }
}

internal fun PdfPages.visibleFrames(): Map<Int, PdfFrame> {
    if (error != null || count == 0 || pane.width == 0) return emptyMap()
    val shown = view.scroll(0f, count, pane.height, ::height)
    var top = -shown.y * height(view.page)
    val frames = mutableMapOf<Int, PdfFrame>()
    for (key in requests()) {
        if (top >= pane.height) break
        val h = height(key.page)
        val bitmap = sheet(key)?.bitmap
        if (bitmap != null) frames[key.page] = PdfFrame(view, pane.width, top, h, bitmap.width, bitmap.height)
        else if (key.page == view.page) break
        if (view.paged) break
        top += h
    }
    return frames
}

@Composable
internal fun BoxScope.PdfPickBar(
    pages: PdfPages, selections: PdfSelections, pick: PdfPick,
    read: (suspend (Int, PdfPassage?) -> Boolean)?,
    onHighlight: (Int, PdfSelection, IntRange) -> Unit, close: (Boolean) -> Unit
) = key(pick) {
    val scope = rememberCoroutineScope()
    var finding by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current.applicationContext
    LaunchedEffect(pick) {
        if (pick.selection != null) return@LaunchedEffect
        val (page, point) = pick.press
        try {
            val map = pick.cached ?: selections.page(page)
            val offset = map.hit(point.x, point.y)
            pick.message = when {
                map.text.isBlank() -> "No selectable text on this page."
                offset == null -> "Press and hold a word to select it."
                else -> {
                    pick.range = map.word(offset)
                    pick.selection = map
                    ""
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            pick.message = "Text access is restricted."
        } catch (_: Exception) {
            pick.message = "Cannot load text on this page."
        } catch (_: OutOfMemoryError) {
            pick.message = "Not enough memory to select text."
        }
    }
    val map = pick.selection
    fun play() {
        if (read == null || map == null || finding) return
        finding = true
        val selected = PdfPassage(map, pick.range.first)
        scope.launch {
            try {
                if (read(pick.press.page, selected)) close(true)
                else pick.message = "Cannot match this selection to the audio."
            } finally {
                finding = false
            }
        }
    }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val frame = pages.visibleFrames()[pick.press.page]
    val first = pick.boxes.firstOrNull()
    val last = pick.boxes.lastOrNull()
    val top = frame?.screen(first?.left ?: pick.press.point.x, first?.top ?: pick.press.point.y)
    val bottom = frame?.screen(last?.right ?: pick.press.point.x, last?.bottom ?: pick.press.point.y)
    Surface(
        modifier = Modifier.align(Alignment.TopStart).offset {
            val pane = pages.pane
            val gap = 28.dp.roundToPx()
            val x = ((top?.x ?: pane.width / 2f) - size.width / 2f).roundToInt()
            val above = (top?.y ?: 0f).roundToInt() - gap - size.height
            val below = (bottom?.y ?: 0f).roundToInt() + gap
            val y = when {
                above >= 0 -> above
                below + size.height <= pane.height -> below
                else -> pane.height - size.height
            }
            IntOffset(x.coerceIn(0, (pane.width - size.width).coerceAtLeast(0)),
                y.coerceIn(0, (pane.height - size.height).coerceAtLeast(0)))
        }.onSizeChanged { size = it }.widthIn(max = 400.dp),
        shape = MaterialTheme.shapes.medium, shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(horizontal = 6.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (map != null && read != null) {
                    TextButton(enabled = !finding, onClick = ::play) {
                        Text(if (finding) "Finding text..." else "Start TTS here")
                    }
                }
                if (map != null) {
                    TextButton(enabled = !finding, onClick = {
                        val excerpt = PdfSpeechPage.excerpt(map, pick.range)
                        if (excerpt != null) {
                            val request = PdfSpeechRequest("selection", 1, 1, 1, excerpt) { null }
                            val token = PdfSpeechBridge.offer(request)
                            if (!PlaybackIntents.startFromReader(context, PlaybackIntents.playPdf(context, token))) {
                                PdfSpeechBridge.discard(token)
                                pick.message = "Could not start speech."
                            }
                        }
                    }) { Text("Speak selection") }
                }
                TextButton(onClick = { close(false) }) { Text("Close selection") }
            }
            if (map != null) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(map.text.substring(pick.range))) }) { Text("Copy") }
                    TextButton(onClick = { onHighlight(pick.press.page, map, pick.range) }) { Text("Highlight or note") }
                    TextButton(onClick = { pick.range = map.sentence(pick.range.first) }) { Text("Select sentence") }
                }
            }
            if (pick.message.isNotBlank()) Text(pick.message, Modifier.padding(8.dp))
        }
    }
}

@Composable
internal fun BoxScope.PdfHandles(pages: PdfPages, pick: PdfPick) {
    val map = pick.selection ?: return
    val frame = pages.visibleFrames()[pick.press.page] ?: return
    for (start in listOf(true, false)) {
        val offset = if (start) pick.range.first else pick.range.last
        val box = map.boxes(offset..offset).firstOrNull() ?: continue
        val anchor = frame.screen(if (start) box.left else box.right, if (start) box.top else box.bottom)
        if (frame.page(anchor) == null || anchor.x !in 0f..pages.pane.width.toFloat() ||
            anchor.y !in 0f..pages.pane.height.toFloat()) continue
        val center = frame.screen((box.left + box.right) / 2, (box.top + box.bottom) / 2)
        val latest by rememberUpdatedState(center)
        Canvas(Modifier.align(Alignment.TopStart).offset {
            IntOffset(anchor.x.roundToInt() - 24.dp.roundToPx(),
                anchor.y.roundToInt() - (if (start) 32 else 16).dp.roundToPx())
        }.size(48.dp).semantics { contentDescription = if (start) "Selection start" else "Selection end" }
            .pointerInput(pick, pages.view, pages.pane) {
                var cursor = Offset.Zero
                detectDragGestures(onDragStart = { cursor = latest }) { change, delta ->
                    change.consume()
                    cursor += delta
                    val point = frame.page(cursor) ?: return@detectDragGestures
                    val hit = map.hit(point.x, point.y) ?: return@detectDragGestures
                    val word = map.word(hit)
                    val old = pick.range
                    if (start && word.first <= old.last) pick.range = word.first..old.last
                    if (!start && word.last >= old.first) pick.range = old.first..word.last
                }
            }) { drawCircle(Color(0xff2673db), 8.dp.toPx()) }
    }
}
