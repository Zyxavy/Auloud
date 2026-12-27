package app.auloud.player.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** The exact integer rectangles used by drawImage, including bitmap crop rounding. */
internal class PdfFrame(
    view: PdfViewport, paneWidth: Int, top: Float, height: Float,
    private val bitmapWidth: Int, private val bitmapHeight: Int
) {
    private val width = paneWidth * view.zoom
    val origin = IntOffset(((paneWidth - width) * view.x).roundToInt(), top.roundToInt())
    val size = IntSize(width.roundToInt(), height.roundToInt())
    val crop = IntOffset(bitmapWidth * view.crop / 100, bitmapHeight * view.crop / 100)
    val source = IntSize(bitmapWidth - 2 * crop.x, bitmapHeight - 2 * crop.y)

    fun screen(x: Float, y: Float) = Offset(
        origin.x + (x * bitmapWidth - crop.x) * size.width / source.width,
        origin.y + (y * bitmapHeight - crop.y) * size.height / source.height
    )

    fun page(point: Offset): Offset? {
        val x = (point.x - origin.x) / size.width
        val y = (point.y - origin.y) / size.height
        if (x < 0 || x >= 1 || y < 0 || y >= 1) return null
        return Offset((crop.x + x * source.width) / bitmapWidth, (crop.y + y * source.height) / bitmapHeight)
    }
}
