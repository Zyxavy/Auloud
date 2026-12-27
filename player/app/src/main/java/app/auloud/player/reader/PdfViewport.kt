package app.auloud.player.reader

import kotlin.math.roundToInt

internal data class PdfRequest(val page: Int, val width: Int, val tile: PdfTile? = null)

internal fun pdfHoldMillis(system: Long) = if (system > 500L) system else minOf(system, 300L)

internal enum class PdfPaper(val label: String, val dark: Boolean = false) {
    Default("Day"), NightContrast("Night contrast", true), Sepia("Sepia"),
    SepiaContrast("Sepia contrast"), Twilight("Twilight", true), Console("Console", true)
}

internal data class PdfViewport(
    val page: Int = 1,
    val zoom: Float = 1f,
    val crop: Int = 0,
    val x: Float = .5f,
    val y: Float = 0f,
    val paged: Boolean = false,
    val night: Boolean = false,
    val following: Boolean = true,
    val paper: PdfPaper = PdfPaper.Default
) {
    fun at(number: Int) = copy(page = number, y = 0f)
    fun encode() = listOf(page, zoom, crop, x, y, paged, night, following).joinToString("|") +
        if (paper == PdfPaper.Default) "" else "|${paper.name}"

    companion object {
        fun restore(value: String?, previewPage: Int?, audioPage: Int?): PdfViewport {
            val saved = runCatching {
                val fields = requireNotNull(value).split('|')
                PdfViewport(
                    fields[0].toInt().coerceAtLeast(1), fields[1].toFloat().coerceIn(1f, 5f),
                    fields[2].toInt().coerceIn(0, 20), fields[3].toFloat().coerceIn(0f, 1f),
                    fields[4].toFloat().coerceIn(0f, 1f), fields[5].toBooleanStrict(),
                    fields[6].toBooleanStrict(), fields[7].toBooleanStrict(),
                    fields.getOrNull(8)?.let(PdfPaper::valueOf) ?: PdfPaper.Default
                ).also { require(it.zoom.isFinite() && it.x.isFinite() && it.y.isFinite()) }
            }.getOrDefault(PdfViewport())
            val page = previewPage ?: audioPage?.takeIf { saved.following } ?: saved.page
            return if (page == saved.page) saved else saved.at(page)
        }
    }

    fun renderWidth(width: Int) = (width * zoom / (1f - crop / 50f)).roundToInt().coerceIn(1, 1200)

    // Offsets are fractions of the cropped page, independent of density and orientation.
    fun scroll(delta: Float, count: Int, paneHeight: Int, height: (Int) -> Float): PdfViewport {
        var number = page
        var offset = y * height(number) - delta
        if (!paged) {
            while (offset < 0 && number > 1) offset += height(--number)
            while (offset >= height(number) && number < count) offset -= height(number++)
        }
        val h = height(number)
        val end = if (paged || number == count) (h - paneHeight).coerceAtLeast(0f) else h
        return copy(page = number, y = offset.coerceIn(0f, end) / h)
    }

    fun pinch(
        scale: Float, previousX: Float, previousY: Float, currentX: Float, currentY: Float,
        width: Int, paneHeight: Int, count: Int, height: (Int) -> Float
    ): PdfViewport {
        if (!scale.isFinite() || scale <= 0f || width <= 0 || paneHeight <= 0 || page !in 1..count) return this
        val nextZoom = (zoom * scale).coerceIn(1f, 5f)
        val ratio = nextZoom / zoom
        // Scale the document point under the old centroid, then place it under the new one.
        val left = (width * (zoom - 1f) * x + previousX) * ratio - currentX
        val overflow = width * (nextZoom - 1f)
        val nextX = if (overflow > 0f) (left / overflow).coerceIn(0f, 1f) else .5f
        val shown = scroll(0f, count, paneHeight, height)
        return shown.copy(zoom = nextZoom, x = nextX)
            .scroll(currentY - previousY * ratio, count, paneHeight) { height(it) * ratio }
    }

    fun requests(width: Int, height: Int, count: Int, pageHeight: (Int) -> Float): List<PdfRequest> {
        if (width <= 0 || height <= 0 || page !in 1..count) return emptyList()
        val result = mutableListOf(PdfRequest(page, renderWidth(width)))
        var bottom = (1 - y) * pageHeight(page)
        var next = page + 1
        while (next <= count && (next == page + 1 || (!paged && bottom < height))) {
            result.add(PdfRequest(next, renderWidth(width)))
            bottom += pageHeight(next++)
        }
        return result
    }
}

internal fun pdfCacheBudget(heap: Long) = (heap / 8).coerceIn(12L shl 20, 24L shl 20)

/** Access-ordered. Evicted images can still be referenced by Android's display list. */
internal class PdfCache<T : Any>(private val limit: Long, private val size: (T) -> Int) {
    private val entries = LinkedHashMap<PdfRequest, T>(8, .75f, true)
    var bytes = 0L
        private set

    operator fun get(key: PdfRequest) = entries[key]

    fun publish(key: PdfRequest, value: T, wanted: List<PdfRequest>): Boolean {
        if (key !in wanted || size(value) > limit) return false
        entries.remove(key)?.let { bytes -= size(it) }
        val iterator = entries.iterator()
        while (bytes + size(value) > limit && iterator.hasNext()) {
            val entry = iterator.next()
            if (wanted.indexOf(entry.key) in 0 until wanted.indexOf(key)) continue
            bytes -= size(entry.value)
            iterator.remove()
        }
        if (bytes + size(value) > limit) return false
        entries[key] = value
        bytes += size(value)
        return true
    }
}
