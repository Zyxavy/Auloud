package app.auloud.player.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.onClick
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import app.auloud.player.storage.PdfSheet
import kotlin.math.abs
import kotlin.math.roundToInt

private val inverse = ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
    -1f, 0f, 0f, 0f, 255f,
    0f, -1f, 0f, 0f, 255f,
    0f, 0f, -1f, 0f, 255f,
    0f, 0f, 0f, 1f, 0f
)))

// Apply a paper tint at draw time. Zooming and changing colors reuse the same page bitmap.
private fun paperFilter(red: Float, green: Float, blue: Float, ink: Float) =
    ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
        red, 0f, 0f, 0f, ink,
        0f, green, 0f, 0f, ink,
        0f, 0f, blue, 0f, ink,
        0f, 0f, 0f, 1f, 0f
    )))

private val paperFilters = mapOf(
    PdfPaper.NightContrast to paperFilter(-1.35f, -1.35f, -1.35f, 298f),
    PdfPaper.Sepia to paperFilter(.88f, .81f, .68f, 29f),
    PdfPaper.SepiaContrast to paperFilter(1.2f, 1.1f, .92f, -52f),
    PdfPaper.Twilight to paperFilter(-.79f, -.77f, -.68f, 228f),
    PdfPaper.Console to ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
        -.35f, 0f, 0f, 0f, 89f,
        0f, -.85f, 0f, 0f, 227f,
        0f, 0f, -.53f, 0f, 140f,
        0f, 0f, 0f, 1f, 0f
    )))
)

private fun DrawScope.drawSheet(sheet: PdfSheet, view: PdfViewport, top: Float, height: Float) {
    val bitmap = sheet.bitmap
    val frame = PdfFrame(view, size.width.roundToInt(), top, height, bitmap.width, bitmap.height)
    drawImage(
        image = bitmap.asImageBitmap(),
        srcOffset = frame.crop,
        srcSize = frame.source,
        dstOffset = frame.origin,
        dstSize = frame.size,
        colorFilter = paperFilters[view.paper] ?: if (view.night) inverse else null
    )
}

private val daySpeechHighlight = Color(0x5CE6A832)
private val nightSpeechHighlight = Color(0x59F0B35A)

@Composable
internal fun PdfCanvas(
    pages: PdfPages,
    selections: PdfSelections,
    modifier: Modifier,
    toggle: () -> Unit,
    pick: PdfPick?,
    speech: PdfSpeechHighlight?,
    marks: Map<Int, List<PdfMarkPaint>>,
    select: (PdfPress) -> Unit,
    browse: (PdfViewport) -> Unit
) {
    val onTap by rememberUpdatedState(toggle)
    val onSelect by rememberUpdatedState(select)
    val scope = rememberCoroutineScope()
    val vertical = rememberScrollableState { delta ->
        val before = pages.view
        val after = before.scroll(delta, pages.count, pages.pane.height, pages::height)
        if (after == before) 0f else {
            browse(after)
            delta
        }
    }
    LaunchedEffect(pages.navigation) { vertical.stopScroll() }
    val swipe = remember { floatArrayOf(0f) }
    val horizontal = rememberDraggableState { delta ->
        val view = pages.view
        val overflow = pages.pane.width * (view.zoom - 1)
        val x = if (overflow > 0) (view.x - delta / overflow).coerceIn(0f, 1f) else .5f
        swipe[0] += delta - (view.x - x) * overflow
        if (x != view.x) browse(view.copy(x = x))
    }
    val enabled = pages.count > 0 && pages.error == null
    PdfCanvasSurface(modifier.clipToBounds().onSizeChanged { pages.pane = it }
        .semantics {
            onClick("Toggle PDF controls") { onTap(); true }
            contentDescription = "PDF page ${pages.lastGood?.first?.page ?: pages.view.page}"
            if (enabled) {
                fun pan(delta: Float): Boolean {
                    val next = pages.view.scroll(delta, pages.count, pages.pane.height, pages::height)
                    if (next == pages.view) return false
                    browse(next)
                    return true
                }
                customActions = listOf(
                    CustomAccessibilityAction("Scroll down") { pan(-pages.pane.height * .8f) },
                    CustomAccessibilityAction("Scroll up") { pan(pages.pane.height * .8f) },
                    CustomAccessibilityAction("Pan left") { browse(pages.view.copy(x = 0f)); true },
                    CustomAccessibilityAction("Pan right") { browse(pages.view.copy(x = 1f)); true }
                )
            }
        }
        .pointerInput(enabled, selections) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val slop = viewConfiguration.touchSlop
                var started = false
                val preparing = scope.launch {
                    delay(80)
                    val page = pages.visibleFrames().entries.firstOrNull {
                        it.value.page(down.position) != null
                    }?.key ?: return@launch
                    started = true
                    selections.warm(page, pressed = true)
                }
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val point = event.changes.singleOrNull()
                    if (point == null || (point.position - down.position).getDistance() > slop) {
                        preparing.cancel()
                    }
                    if (event.changes.count { it.pressed } >= 2) {
                        if (event.changes.any { it.pressed && it.previousPressed }) {
                            val previous = event.calculateCentroid(useCurrent = false)
                            val current = event.calculateCentroid()
                            val view = pages.view
                            val next = view.pinch(
                                event.calculateZoom(), previous.x, previous.y, current.x, current.y,
                                size.width, size.height, pages.count, pages::height
                            )
                            if (next != view) browse(next)
                        }
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                // A long press may already be waiting for this same extraction.
                if (!started) preparing.cancel()
            }
        }
        .scrollable(vertical, Orientation.Vertical, enabled = enabled)
        .draggable(horizontal, Orientation.Horizontal, enabled = enabled,
            onDragStarted = { swipe[0] = 0f },
            onDragStopped = {
                val view = pages.view
                if (view.paged && abs(swipe[0]) > pages.pane.width * .12f) {
                    val next = view.page + if (swipe[0] < 0) 1 else -1
                    if (next in 1..pages.count) browse(view.at(next))
                }
            })
        .pointerInput(enabled) {
            detectTapGestures(onTap = { onTap() }, onLongPress = { point ->
                for ((page, frame) in pages.visibleFrames()) {
                    val hit = frame.page(point) ?: continue
                    onSelect(PdfPress(page, hit))
                    break
                }
            })
        }
    ) {
        val view = pages.view
        val wanted = pages.requests()
        val current = wanted.firstOrNull()?.let(pages::sheet)
        if (current == null) {
            if (pages.error != null) pages.lastGood?.let { (old, sheet) ->
                val h = size.width * old.zoom * sheet.aspect
                drawSheet(sheet, old, -old.y * h, h)
            }
            return@PdfCanvasSurface
        }
        val shown = view.scroll(0f, pages.count, pages.pane.height, pages::height)
        var top = -shown.y * pages.height(view.page)
        for (key in wanted) {
            if (top >= size.height) break
            val h = pages.height(key.page)
            pages.sheet(key)?.let { drawSheet(it, view, top, h) }
            if (view.paged) break
            top += h
        }
        val frames = pages.visibleFrames()
        for (key in pages.details(frames)) {
            val sheet = pages.sheet(key) ?: continue
            drawImage(
                sheet.bitmap.asImageBitmap(), dstOffset = requireNotNull(key.tile).offset,
                colorFilter = paperFilters[view.paper] ?: if (view.night) inverse else null
            )
        }
        for ((number, highlights) in marks) {
            val frame = frames[number] ?: continue
            clipRect(
                frame.origin.x.toFloat(), frame.origin.y.toFloat(),
                (frame.origin.x + frame.size.width).toFloat(), (frame.origin.y + frame.size.height).toFloat()
            ) {
                for (highlight in highlights) for (box in highlight.boxes) {
                    val start = frame.screen(box.left, box.top)
                    val end = frame.screen(box.right, box.bottom)
                    drawRect(highlight.color.copy(alpha = .28f), start, Size(end.x - start.x, end.y - start.y))
                    drawLine(highlight.color.copy(alpha = .95f), Offset(start.x, end.y), end, 2.dp.toPx())
                }
            }
        }
        if (speech != null && speech.boxes.isNotEmpty()) frames[speech.page]?.let { frame ->
            val color = if (view.night) nightSpeechHighlight else daySpeechHighlight
            val corner = CornerRadius(3.dp.toPx())
            clipRect(
                frame.origin.x.toFloat(), frame.origin.y.toFloat(),
                (frame.origin.x + frame.size.width).toFloat(), (frame.origin.y + frame.size.height).toFloat()
            ) {
                fun paint(boxes: List<PdfGlyph>, tint: Color) {
                    for (box in boxes) {
                        val start = frame.screen(box.left, box.top)
                        val end = frame.screen(box.right, box.bottom)
                        val width = end.x - start.x
                        val height = end.y - start.y
                        if (width > 0f && height > 0f) {
                            drawRoundRect(tint, start, Size(width, height), corner)
                        }
                    }
                }
                paint(speech.contextBoxes, color.copy(alpha = if (view.night) .19f else .15f))
                paint(speech.boxes, color)
            }
        }
        if (pick != null) frames[pick.press.page]?.let { frame ->
            clipRect(
                frame.origin.x.toFloat(), frame.origin.y.toFloat(),
                (frame.origin.x + frame.size.width).toFloat(), (frame.origin.y + frame.size.height).toFloat()
            ) {
                for (box in pick.boxes) {
                    val start = frame.screen(box.left, box.top)
                    val end = frame.screen(box.right, box.bottom)
                    drawRect(Color(0x663889ff), start, Size(end.x - start.x, end.y - start.y))
                }
            }
        }
        pages.drawn.trySend(shown to current)
    }
}

@Composable
private fun PdfCanvasSurface(modifier: Modifier, draw: DrawScope.() -> Unit) {
    val system = LocalViewConfiguration.current
    val gestures = remember(system) {
        object : ViewConfiguration by system {
            override val longPressTimeoutMillis get() = pdfHoldMillis(system.longPressTimeoutMillis)
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides gestures) {
        Canvas(modifier, onDraw = draw)
    }
}
