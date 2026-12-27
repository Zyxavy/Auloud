package app.auloud.player.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.auloud.player.storage.PdfRegion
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

    // Render only pixels that the preview would otherwise stretch. Keep each tile
    // within the same 1200 px limit as the whole-page preview.
    fun tiles(page: Int, pane: IntSize): List<PdfTile> {
        if (size.width <= source.width && size.height <= source.height) return emptyList()
        val start = screen(0f, 0f)
        val extent = screen(1f, 1f) - start
        val bottom = minOf(pane.height, origin.y + size.height)
        return buildList {
            for (y in maxOf(0, origin.y) until bottom step 1200) {
                for (x in 0 until pane.width step 1200) {
                    val region = PdfRegion(
                        minOf(1200, pane.width - x), minOf(1200, bottom - y),
                        extent.x, extent.y, x - start.x, y - start.y
                    )
                    add(PdfTile(page, IntOffset(x, y), region))
                }
            }
        }
    }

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

internal data class PdfTile(val page: Int, val offset: IntOffset, val region: PdfRegion)
