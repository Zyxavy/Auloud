package app.auloud.player.ingest

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.reader.OriginalPdfSource
import app.auloud.player.reader.PdfSelection
import app.auloud.player.reader.extractPdfGlyphs
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.openPdfPages
import app.auloud.player.storage.renderPage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

class PdfPlacementTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    @Test
    fun overlays() = runBlocking {
        val count = InstrumentationRegistry.getArguments().getString("count", "20").toInt()
        val dir = File(checkNotNull(context.getExternalFilesDir(null)), "pdf1-$count")
        check(dir.isDirectory || dir.mkdirs())
        PDFBoxResourceLoader.init(context)
        val late = count * 9 / 10
        val failures = mutableListOf<String>()
        for (damaged in listOf(false, true)) {
            val file = BaselineBooks.readerPdf(dir, count, damaged)
            val pages = if (damaged) listOf(1, count - 1, count) else (1..7).toList() + late
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                openPdfPages(context, FileBundleStorage(), file.absolutePath).use { renderer ->
                    check(renderer.pageCount == count && doc.numberOfPages == count)
                    for (page in pages) {
                        val row = JSONObject().put("file", file.name).put("page", page)
                        val stripper = Glyphs(page)
                        val text = try {
                            stripper.getText(doc).trim()
                        } catch (e: Exception) {
                            row.put("extract_error", e.javaClass.name)
                            null
                        }
                        row.put("glyphs", stripper.positions.size).put("prefix", text?.take(160))
                        val lines = fixtureLines(page)
                        val expected = lines.joinToString("\n") { it.text }
                        val glyphs = stripper.positions.filterNot { it.unicode.isNullOrBlank() }
                        val raw = glyphs.joinToString("") { it.unicode.orEmpty() }
                        val scan = page == 7
                        val contentOk = text != null && if (scan) {
                            text.isBlank() && stripper.positions.isEmpty()
                        } else {
                            raw == expected.compact() && text.compact() == raw
                        }
                        val split = contentOk && !scan && (text.orEmpty().breaks() - expected.breaks()).isNotEmpty()
                        row.put("content_ok", contentOk).put("split_text", split)
                        var aligned = false
                        val bitmap = try {
                            renderer.renderPage(page - 1, 1200)
                        } catch (e: Exception) {
                            row.put("render_error", e.javaClass.name)
                            null
                        }
                        if (bitmap != null) {
                            try {
                                val pdf = doc.getPage(page - 1)
                                val crop = pdf.cropBox
                                val rotated = pdf.rotation == 90
                                val sx = bitmap.width / (if (rotated) crop.height else crop.width)
                                val sy = bitmap.height / (if (rotated) crop.width else crop.height)
                                val canvas = Canvas(bitmap)
                                val paint = Paint().apply {
                                    color = Color.RED
                                    style = Paint.Style.STROKE
                                    strokeWidth = 1f
                                }
                                val boxes = JSONArray()
                                val rectangles = mutableListOf<RectF>()
                                for (glyph in glyphs) {
                                    // PDFBox x/y already include crop translation and page rotation.
                                    val x = glyph.x
                                    val y = glyph.y
                                    val w = glyph.widthDirAdj
                                    val h = glyph.heightDir
                                    val rect = if (rotated) RectF(x, y, x + h, y + w)
                                        else RectF(x, y - h, x + w, y)
                                    rect.set(rect.left * sx, rect.top * sy, rect.right * sx, rect.bottom * sy)
                                    rectangles.add(rect)
                                    if (boxes.length() < 3) boxes.put(rect.toShortString())
                                }
                                val ink = rectangles.map { it.coversInk(bitmap) }
                                row.put("target_boxes", ink.size).put("target_ink_hits", ink.count { it })
                                aligned = ink.size == expected.compact().length && ink.all { it }
                                if (scan) {
                                    val imageInk = RectF(80 * sx, 192 * sy, 480 * sx, 492 * sy).coversInk(bitmap)
                                    row.put("image_ink", imageInk)
                                    aligned = aligned && imageInk
                                }
                                var offset = 0
                                val misplaced = JSONArray()
                                for (line in lines) {
                                    val length = line.text.compact().length
                                    val x = if (rotated) line.y - crop.lowerLeftY else line.x - crop.lowerLeftX
                                    val y = if (rotated) line.x - crop.lowerLeftX else crop.upperRightY - line.y
                                    val placed = (0 until length).all { i ->
                                        val g = glyphs.getOrNull(offset + i) ?: return@all false
                                        val along = if (rotated) g.y - y else g.x - x
                                        val across = if (rotated) g.x - x else g.y - y
                                        abs(across) <= 1f && (if (i == 0) abs(along) <= 1f else along in 0f..line.span) &&
                                            ink[offset + i]
                                    }
                                    if (!placed) misplaced.put("(${line.x},${line.y})")
                                    line.fragment?.let { part ->
                                        val start = offset + line.text.compact().indexOf(part)
                                        val range = start until start + part.length
                                        val key = part.removeSuffix("-")
                                        row.put(key + "_ink_hits", range.count { ink.getOrNull(it) == true })
                                            .put(key + "_text_ok", raw.startsWith(part, start))
                                    }
                                    offset += length
                                }
                                row.put("misplaced_lines", misplaced)
                                aligned = aligned && misplaced.length() == 0
                                for (rect in rectangles) canvas.drawRect(rect, paint)
                                val png = File(dir, "${file.nameWithoutExtension}-p$page.png")
                                png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                                row.put("overlay", png.name).put("rotation", pdf.rotation)
                                    .put("crop", crop.toString()).put("first_boxes_px", boxes)
                                    .put("width", bitmap.width).put("height", bitmap.height)
                            } catch (e: Exception) {
                                row.put("overlay_error", e.toString())
                            } finally {
                                bitmap.recycle()
                            }
                        }
                        row.put("aligned", aligned)
                        if (!(damaged && page == count - 1) && (!contentOk || !aligned || !row.has("overlay"))) {
                            failures.add("${file.name} page $page")
                        }
                        runner.sendStatus(0, Bundle().apply { putString("performanceMeasurements", row.toString()) })
                    }
                }
            }
        }
        check(failures.isEmpty()) { "Placement failed on $failures" }
    }

    private data class Line(val x: Int, val y: Int, val text: String, val fragment: String? = null, val span: Float = 460f)

    private fun fixtureLines(page: Int) = buildList {
        if (page == 7) return@buildList
        add(Line(72, 700, "Page $page sentence one begins at the harbor."))
        when (page) {
            4 -> for ((column, x) in listOf(72, 320).withIndex()) {
                add(Line(x, 640, "Column ${column + 1} begins here.", span = 220f))
                add(Line(x, 616, "The ferry arrives at noon.", span = 220f))
            }
            5 -> {
                add(Line(72, 640, "The keeper checks the light-", "light-"))
                add(Line(72, 616, "house before dark.", "house"))
            }
            6 -> repeat(2) { add(Line(72, 640 - it * 24, "The same bell rings.")) }
            else -> for (n in 2..24) add(Line(72, 724 - n * 24, "Page $page sentence $n follows the river to the sea."))
        }
    }

    private fun String.compact() = filterNot { it.isWhitespace() }

    private fun String.breaks(): Set<Int> = buildSet {
        var offset = 0
        for (ch in this@breaks) {
            if (ch.isWhitespace()) add(offset) else offset++
        }
    }

    private class Glyphs(page: Int) : PDFTextStripper() {
        val positions = mutableListOf<TextPosition>()
        init {
            startPage = page
            endPage = page
        }

        override fun processTextPosition(text: TextPosition) {
            positions.add(text)
            super.processTextPosition(text)
        }
    }
}

class PdfSelectionDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun selectionOnRenderedPages() = runBlocking {
        val file = BaselineBooks.readerPdf(context.cacheDir, 20, false)
        val source = OriginalPdfSource(FileBundleStorage(), file.absolutePath)
        openPdfPages(context, source.storage, source.path).use { renderer ->
            for (page in 1..7) {
                val map = PdfSelection(extractPdfGlyphs(context, source, page))
                if (page == 7) {
                    check(map.text.isBlank())
                    continue
                }
                val token = when (page) {
                    5 -> "lighthouse"
                    6 -> "bell"
                    else -> "harbor"
                }
                val start = map.text.lastIndexOf(token)
                check(start >= 0) { "Page $page lacks $token in ${map.text.take(160)}" }
                if (page == 6) check(start > map.text.indexOf(token))
                if (page == 4) check(map.uncertain)
                val bitmap = renderer.renderPage(page - 1, 1200)
                try {
                    for (index in start until start + token.length) {
                        val box = map.boxes(index..index).single()
                        val hit = map.hit((box.left + box.right) / 2, (box.top + box.bottom) / 2)
                        check(hit == index) { "Page $page expected $index at $box, got $hit" }
                        val rect = RectF(box.left * bitmap.width, box.top * bitmap.height,
                            box.right * bitmap.width, box.bottom * bitmap.height)
                        check(rect.coversInk(bitmap)) { "No ink on page $page at $rect" }
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }
}

private fun RectF.coversInk(bitmap: Bitmap): Boolean {
    if (!(left >= 0 && top >= 0 && right <= bitmap.width && bottom <= bitmap.height &&
            left < right && top < bottom)) return false
    for (y in top.toInt() until kotlin.math.ceil(bottom).toInt()) {
        for (x in left.toInt() until kotlin.math.ceil(right).toInt()) {
            if (Color.red(bitmap.getPixel(x, y)) < 128) return true
        }
    }
    return false
}
