package app.auloud.player.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.remember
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.auloud.player.storage.PdfSheet
import kotlin.math.abs
import kotlin.math.roundToInt

private val inverse = ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
    -1f, 0f, 0f, 0f, 255f,
    0f, -1f, 0f, 0f, 255f,
    0f, 0f, -1f, 0f, 255f,
    0f, 0f, 0f, 1f, 0f
)))

private fun DrawScope.drawSheet(sheet: PdfSheet, view: PdfViewport, top: Float, height: Float) {
    val bitmap = sheet.bitmap
    val dx = bitmap.width * view.crop / 100
    val dy = bitmap.height * view.crop / 100
    val width = size.width * view.zoom
    drawImage(
        image = bitmap.asImageBitmap(),
        srcOffset = IntOffset(dx, dy),
        srcSize = IntSize(bitmap.width - 2 * dx, bitmap.height - 2 * dy),
        dstOffset = IntOffset(((size.width - width) * view.x).roundToInt(), top.roundToInt()),
        dstSize = IntSize(width.roundToInt(), height.roundToInt()),
        colorFilter = if (view.night) inverse else null
    )
}

@Composable
internal fun PdfCanvas(
    pages: PdfPages,
    modifier: Modifier,
    toggle: () -> Unit,
    browse: (PdfViewport) -> Unit
) {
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
    Canvas(modifier.clipToBounds().onSizeChanged { pages.pane = it }
        .semantics {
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
        .pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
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
        .clickable(onClickLabel = "Toggle PDF controls", onClick = toggle)
    ) {
        val view = pages.view
        val wanted = pages.requests()
        val current = wanted.firstOrNull()?.let(pages::sheet)
        if (current == null) {
            if (pages.error != null) pages.lastGood?.let { (old, sheet) ->
                val h = size.width * old.zoom * sheet.aspect
                drawSheet(sheet, old, -old.y * h, h)
            }
            return@Canvas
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
        pages.drawn.trySend(shown to current)
    }
}
