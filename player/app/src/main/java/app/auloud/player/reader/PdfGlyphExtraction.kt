package app.auloud.player.reader

import android.content.Context
import android.os.ParcelFileDescriptor
import app.auloud.player.ingest.MAX_PDF_BYTES
import app.auloud.player.storage.cacheSourceFile
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageTree
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.File
import java.io.IOException
import java.io.Writer
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Upper bound on extracted glyphs per page to protect low-memory devices. */
internal const val MAX_PAGE_GLYPHS: Int = 65_536

private const val SPACING_TOLERANCE: Float = 0.5f
private const val AVERAGE_CHAR_TOLERANCE: Float = 0.3f
private const val LINE_OVERLAP_TOLERANCE: Float = 0.1f
private const val BACKWARD_JUMP_TOLERANCE: Float = 1f

/**
 * Extracts ordered glyphs (including whitespace and newlines) for one 1-based [page]
 * in normalized rendered full-page coordinates (`0..1`).
 *
 * Must be called on an I/O dispatcher. Throws [SecurityException] when access, password,
 * or PDF copying/extraction permissions deny reading text; returns an empty list on
 * blank or image-only (scanned) pages; propagates other exceptions on invalid pages or
 * damaged streams.
 */
internal suspend fun extractPdfGlyphs(
    context: Context,
    source: OriginalPdfSource,
    page: Int
): List<PdfGlyph> = extractPdfGlyphsWith(
    context = context,
    source = source,
    page = page,
    cacheFile = { ctx, descriptor -> cacheSourceFile(ctx, descriptor, ".pdf", MAX_PDF_BYTES) },
    initResources = { ctx -> PDFBoxResourceLoader.init(ctx.applicationContext ?: ctx) },
    extractFile = ::extractPdfGlyphsFromFile
)

internal suspend fun extractPdfGlyphsWith(
    context: Context,
    source: OriginalPdfSource,
    page: Int,
    cacheFile: suspend (Context, ParcelFileDescriptor) -> File,
    initResources: (Context) -> Unit,
    extractFile: (File, Int, () -> Unit) -> List<PdfGlyph>
): List<PdfGlyph> {
    require(page >= 1) { "PDF page must be >= 1, got $page" }
    val coroutineContext = currentCoroutineContext()
    coroutineContext.ensureActive()
    val descriptor = source.storage.openReadDescriptor(source.path)
        ?: throw IOException("PDF source unavailable: ${source.path}")
    val file = cacheFile(context, descriptor)
    try {
        coroutineContext.ensureActive()
        initResources(context)
        return extractFile(file, page) { coroutineContext.ensureActive() }
    } finally {
        file.delete()
    }
}

/** Only for the immutable, atomically staged preview copy owned by PickedDocument. */
internal suspend fun stagedPdfGlyphs(context: Context, file: File, page: Int): List<PdfGlyph> {
    val job = currentCoroutineContext()
    job.ensureActive()
    PDFBoxResourceLoader.init(context)
    return extractPdfGlyphsFromFile(file, page) { job.ensureActive() }
}

private fun extractPdfGlyphsFromFile(
    file: File,
    page: Int,
    ensureActive: () -> Unit
): List<PdfGlyph> {
    val document = try {
        PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
    } catch (error: InvalidPasswordException) {
        throw SecurityException("This PDF requires a password to extract text.", error)
    }
    return document.use { doc ->
        ensureActive()
        requireExtractionPermitted(doc.currentAccessPermission)
        val totalPages = doc.numberOfPages
        require(page in 1..totalPages) { "PDF page $page out of 1..$totalPages" }
        val target = doc.getPage(page - 1)
        if (!target.hasContents()) return@use emptyList()
        val cropBox = target.cropBox ?: target.mediaBox ?: return@use emptyList()
        val cropWidth = cropBox.width
        val cropHeight = cropBox.height
        if (!cropWidth.isFinite() || !cropHeight.isFinite() || cropWidth <= 0f || cropHeight <= 0f) {
            return@use emptyList()
        }
        val rotation = normalizePdfRotation(target.rotation)
        val stripper = PageGlyphStripper(
            targetPage = target,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            pageRotation = rotation,
            maxGlyphs = MAX_PAGE_GLYPHS,
            ensureActive = ensureActive
        )
        stripper.writeText(doc, NullWriter)
        stripper.glyphs
    }
}

internal fun requireExtractionPermitted(permission: AccessPermission?) {
    if (permission?.canExtractContent() != true) {
        throw SecurityException("This PDF does not allow copying or extracting text.")
    }
}

internal fun normalizePdfRotation(rotation: Int): Int {
    val normalized = ((rotation % 360) + 360) % 360
    return if (normalized == 90 || normalized == 180 || normalized == 270) normalized else 0
}

/**
 * Screen-space advance direction (`0` = LTR, `90` = TTB, `180` = RTL, `270` = BTT)
 * for a glyph whose PDF-space [textDir] is rendered on a page rotated by [pageRotation].
 */
internal fun netScreenDirection(textDir: Float, pageRotation: Int): Int {
    val textAngle = if (textDir.isFinite()) normalizePdfRotation(textDir.toInt()) else 0
    return normalizePdfRotation(normalizePdfRotation(pageRotation) - textAngle)
}

internal fun normalizeGlyphText(raw: String): String {
    if (raw.isEmpty()) return ""
    val normalized = if (raw.any { it in '\uFB00'..'\uFDFF' || it in '\uFE70'..'\uFEFE' }) {
        Normalizer.normalize(raw, Normalizer.Form.NFKC)
    } else {
        raw
    }
    return normalized.replace("\r\n", "\n").replace('\r', '\n')
}

internal data class PdfNormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/**
 * Projects a glyph's crop-local PDF user-space baseline ([startX], [startY]) to ([endX], [endY])
 * and ascent direction ([ascentDx], [ascentDy]) with [height] into normalized rendered full-page
 * coordinates (`0..1`) accounting for [pageRotation] and crop dimensions ([cropWidth], [cropHeight]).
 *
 * Matches PDF1 PdfPlacementTest for unrotated, cropped and 90-degree rotated pages while also
 * supporting 180/270 rotations and rotated text matrices (such as landscape PDFs).
 */
internal fun normalizeGlyphBounds(
    startX: Float,
    startY: Float,
    endX: Float,
    endY: Float,
    ascentDx: Float,
    ascentDy: Float,
    height: Float,
    cropWidth: Float,
    cropHeight: Float,
    pageRotation: Int
): PdfNormalizedRect? {
    if (!cropWidth.isFinite() || !cropHeight.isFinite() || cropWidth <= 0f || cropHeight <= 0f) {
        return null
    }
    if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite() || !height.isFinite()) {
        return null
    }
    val safeHeight = abs(height)
    val upLength = if (ascentDx.isFinite() && ascentDy.isFinite()) hypot(ascentDx, ascentDy) else 0f
    val ux: Float
    val uy: Float
    if (upLength > 1e-6f) {
        ux = (ascentDx / upLength) * safeHeight
        uy = (ascentDy / upLength) * safeHeight
    } else {
        ux = 0f
        uy = safeHeight
    }
    val rotation = normalizePdfRotation(pageRotation)

    fun projectX(px: Float, py: Float): Float = when (rotation) {
        90 -> py / cropHeight
        180 -> (cropWidth - px) / cropWidth
        270 -> (cropHeight - py) / cropHeight
        else -> px / cropWidth
    }

    fun projectY(px: Float, py: Float): Float = when (rotation) {
        90 -> px / cropWidth
        180 -> py / cropHeight
        270 -> (cropWidth - px) / cropWidth
        else -> (cropHeight - py) / cropHeight
    }

    val x0 = projectX(startX, startY)
    val y0 = projectY(startX, startY)
    val x1 = projectX(endX, endY)
    val y1 = projectY(endX, endY)
    val x2 = projectX(startX + ux, startY + uy)
    val y2 = projectY(startX + ux, startY + uy)
    val x3 = projectX(endX + ux, endY + uy)
    val y3 = projectY(endX + ux, endY + uy)

    val left = minOf(x0, x1, x2, x3).coerceIn(0f, 1f)
    val top = minOf(y0, y1, y2, y3).coerceIn(0f, 1f)
    val right = maxOf(x0, x1, x2, x3).coerceIn(0f, 1f)
    val bottom = maxOf(y0, y1, y2, y3).coerceIn(0f, 1f)
    return PdfNormalizedRect(left = left, top = top, right = right, bottom = bottom)
}

internal data class PdfExtractedPosition(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val dir: Float,
    val dirX: Float,
    val dirY: Float,
    val dirWidth: Float,
    val dirHeight: Float,
    val spaceWidth: Float
)

/**
 * Emits ordered [PdfGlyph] items (including explicit and inferred whitespace and newlines)
 * from PDFBox article streams using text-direction-adjusted coordinates so rotated pages
 * keep words intact instead of splitting on wide letters.
 */
internal fun orderPageGlyphs(
    articles: List<List<PdfExtractedPosition>>,
    pageRotation: Int = 0,
    maxGlyphs: Int = MAX_PAGE_GLYPHS,
    ensureActive: () -> Unit = {}
): List<PdfGlyph> {
    if (maxGlyphs <= 0) return emptyList()
    val result = ArrayList<PdfGlyph>()
    var lastEmitted: PdfGlyph? = null
    var lastEmittedDir = 0

    for (article in articles) {
        if (article.isEmpty()) continue
        var hasLine = false
        var lineMaxY = -Float.MAX_VALUE
        var lineMaxHeight = -1f
        var endOfLastTextX = -1f
        var lastDirX = 0f
        var lastSpaceWidth = -1f
        var avgCharWidth = -1f
        var lastDir = Float.NaN

        val priorArticleGlyph = lastEmitted
        if (priorArticleGlyph != null && !priorArticleGlyph.text.endsWith("\n")) {
            if (result.size + 1 >= maxGlyphs) throw IOException("Page exceeds the selection limit")
            val breakGlyph = newlineGlyph(priorArticleGlyph, lastEmittedDir)
            result.add(breakGlyph)
            lastEmitted = breakGlyph
        }

        for (pos in article) {
            ensureActive()
            if (result.size >= maxGlyphs) throw IOException("Page exceeds the selection limit")
            if (pos.text.isEmpty()) continue

            val netDir = netScreenDirection(pos.dir, pageRotation)
            val spaceWidth = pos.spaceWidth
            val deltaSpace = if (spaceWidth <= 0f || !spaceWidth.isFinite()) {
                Float.MAX_VALUE
            } else if (lastSpaceWidth < 0f) {
                spaceWidth * SPACING_TOLERANCE
            } else {
                (spaceWidth + lastSpaceWidth) / 2f * SPACING_TOLERANCE
            }
            val charWidth = pos.dirWidth / pos.text.length.coerceAtLeast(1)
            val nextAvgCharWidth = when {
                charWidth <= 0f || !charWidth.isFinite() -> avgCharWidth
                avgCharWidth < 0f -> charWidth
                else -> (avgCharWidth + charWidth) / 2f
            }
            val deltaCharWidth = if (nextAvgCharWidth > 0f) {
                nextAvgCharWidth * AVERAGE_CHAR_TOLERANCE
            } else {
                0f
            }
            val wordGapThreshold = when {
                deltaSpace < Float.MAX_VALUE && deltaCharWidth > 0f -> minOf(deltaSpace, deltaCharWidth)
                deltaSpace < Float.MAX_VALUE -> deltaSpace
                deltaCharWidth > 0f -> deltaCharWidth
                else -> Float.MAX_VALUE
            }
            val expectedNextX = if (endOfLastTextX >= 0f && wordGapThreshold < Float.MAX_VALUE) {
                endOfLastTextX + wordGapThreshold
            } else {
                Float.MAX_VALUE
            }

            val currentGlyph = PdfGlyph(pos.text, pos.left, pos.top, pos.right, pos.bottom)
            if (hasLine) {
                val directionChanged = pos.dir != lastDir
                val verticallySeparated = !verticalOverlap(pos.dirY, pos.dirHeight, lineMaxY, lineMaxHeight)
                val jumpedBackwards = pos.dirX + pos.dirWidth * 0.5f < lastDirX - BACKWARD_JUMP_TOLERANCE
                if (directionChanged || verticallySeparated || jumpedBackwards) {
                    val prior = lastEmitted
                    if (prior != null && !prior.text.endsWith("\n")) {
                        if (result.size + 1 >= maxGlyphs) throw IOException("Page exceeds the selection limit")
                        val breakGlyph = newlineGlyph(prior, lastEmittedDir)
                        result.add(breakGlyph)
                        lastEmitted = breakGlyph
                    }
                    lineMaxY = -Float.MAX_VALUE
                    lineMaxHeight = -1f
                    endOfLastTextX = -1f
                    avgCharWidth = -1f
                } else {
                    val prior = lastEmitted
                    if (prior != null &&
                        expectedNextX < pos.dirX &&
                        prior.text.isNotEmpty() &&
                        !prior.text.last().isWhitespace() &&
                        !pos.text.first().isWhitespace()
                    ) {
                        if (result.size + 1 >= maxGlyphs) throw IOException("Page exceeds the selection limit")
                        val gapGlyph = spaceGlyph(prior, currentGlyph, netDir)
                        result.add(gapGlyph)
                        lastEmitted = gapGlyph
                        lastEmittedDir = netDir
                    }
                    if (spaceWidth > 0f && spaceWidth.isFinite() && deltaSpace < Float.MAX_VALUE &&
                        abs(pos.dirX - lastDirX) > spaceWidth + deltaSpace
                    ) {
                        lineMaxY = -Float.MAX_VALUE
                        lineMaxHeight = -1f
                    }
                }
            }

            if (result.size >= maxGlyphs) throw IOException("Page exceeds the selection limit")
            result.add(currentGlyph)
            hasLine = true
            lastEmitted = currentGlyph
            lastEmittedDir = netDir
            if (pos.dirY >= lineMaxY) lineMaxY = pos.dirY
            lineMaxHeight = maxOf(lineMaxHeight, pos.dirHeight)
            endOfLastTextX = pos.dirX + pos.dirWidth
            lastDirX = pos.dirX
            lastDir = pos.dir
            if (spaceWidth > 0f && spaceWidth.isFinite()) lastSpaceWidth = spaceWidth
            avgCharWidth = nextAvgCharWidth
        }
    }

    if (result.none { glyph -> glyph.text.any { !it.isWhitespace() } }) return emptyList()
    return result
}

private fun verticalOverlap(y1: Float, height1: Float, y2: Float, height2: Float): Boolean =
    abs(y1 - y2) <= LINE_OVERLAP_TOLERANCE ||
        (y2 <= y1 && y2 >= y1 - height1) ||
        (y1 <= y2 && y1 >= y2 - height2)

private fun spaceGlyph(prev: PdfGlyph, next: PdfGlyph, screenDir: Int): PdfGlyph {
    val left: Float
    val top: Float
    val right: Float
    val bottom: Float
    when (screenDir) {
        90 -> {
            left = minOf(prev.left, next.left)
            right = maxOf(prev.right, next.right)
            if (next.top >= prev.bottom) {
                top = prev.bottom
                bottom = next.top
            } else {
                val mid = ((prev.bottom + next.top) * 0.5f).coerceIn(0f, 1f)
                top = mid
                bottom = mid
            }
        }
        180 -> {
            top = minOf(prev.top, next.top)
            bottom = maxOf(prev.bottom, next.bottom)
            if (prev.left >= next.right) {
                left = next.right
                right = prev.left
            } else {
                val mid = ((prev.left + next.right) * 0.5f).coerceIn(0f, 1f)
                left = mid
                right = mid
            }
        }
        270 -> {
            left = minOf(prev.left, next.left)
            right = maxOf(prev.right, next.right)
            if (prev.top >= next.bottom) {
                top = next.bottom
                bottom = prev.top
            } else {
                val mid = ((prev.top + next.bottom) * 0.5f).coerceIn(0f, 1f)
                top = mid
                bottom = mid
            }
        }
        else -> {
            top = minOf(prev.top, next.top)
            bottom = maxOf(prev.bottom, next.bottom)
            if (next.left >= prev.right) {
                left = prev.right
                right = next.left
            } else {
                val mid = ((prev.right + next.left) * 0.5f).coerceIn(0f, 1f)
                left = mid
                right = mid
            }
        }
    }
    return PdfGlyph(
        text = " ",
        left = left.coerceIn(0f, 1f),
        top = top.coerceIn(0f, 1f),
        right = right.coerceIn(0f, 1f),
        bottom = bottom.coerceIn(0f, 1f)
    )
}

private fun newlineGlyph(prev: PdfGlyph, screenDir: Int): PdfGlyph = when (screenDir) {
    90 -> PdfGlyph("\n", prev.left, prev.bottom, prev.right, prev.bottom)
    180 -> PdfGlyph("\n", prev.left, prev.top, prev.left, prev.bottom)
    270 -> PdfGlyph("\n", prev.left, prev.top, prev.right, prev.top)
    else -> PdfGlyph("\n", prev.right, prev.top, prev.right, prev.bottom)
}

private fun toExtractedPosition(
    position: TextPosition,
    cropWidth: Float,
    cropHeight: Float,
    pageRotation: Int
): PdfExtractedPosition? {
    val text = normalizeGlyphText(position.unicode.orEmpty())
    if (text.isEmpty()) return null
    val matrix = position.textMatrix
    val bounds = normalizeGlyphBounds(
        startX = matrix.translateX,
        startY = matrix.translateY,
        endX = position.endX,
        endY = position.endY,
        ascentDx = matrix.shearX,
        ascentDy = matrix.scaleY,
        height = position.heightDir,
        cropWidth = cropWidth,
        cropHeight = cropHeight,
        pageRotation = pageRotation
    ) ?: return null
    val dirX = position.xDirAdj
    val dirY = position.yDirAdj
    val dirWidth = position.widthDirAdj
    val dirHeight = position.heightDir
    if (!dirX.isFinite() || !dirY.isFinite() || !dirWidth.isFinite() || !dirHeight.isFinite()) {
        return null
    }
    return PdfExtractedPosition(
        text = text,
        left = bounds.left,
        top = bounds.top,
        right = bounds.right,
        bottom = bounds.bottom,
        dir = position.dir,
        dirX = dirX,
        dirY = dirY,
        dirWidth = abs(dirWidth),
        dirHeight = abs(dirHeight),
        spaceWidth = abs(position.widthOfSpace)
    )
}

private class PageGlyphStripper(
    private val targetPage: PDPage,
    private val cropWidth: Float,
    private val cropHeight: Float,
    private val pageRotation: Int,
    private val maxGlyphs: Int,
    private val ensureActive: () -> Unit
) : PDFTextStripper() {
    var glyphs: List<PdfGlyph> = emptyList()
        private set
    private var seenPositions = 0

    init {
        startPage = 0
        endPage = 0
    }

    override fun processPages(pages: PDPageTree) {
        ensureActive()
        if (!targetPage.hasContents()) return
        processPage(targetPage)
    }

    override fun processTextPosition(text: TextPosition) {
        ensureActive()
        if (text.unicode.isNullOrEmpty()) return
        if (seenPositions >= maxGlyphs) throw IOException("Page exceeds the selection limit")
        seenPositions++
        super.processTextPosition(text)
    }

    override fun writePage() {
        ensureActive()
        val articles = getCharactersByArticle().orEmpty().map { article ->
            article.mapNotNull { position ->
                ensureActive()
                toExtractedPosition(position, cropWidth, cropHeight, pageRotation)
            }
        }
        glyphs = orderPageGlyphs(articles, pageRotation, maxGlyphs, ensureActive)
    }
}

private object NullWriter : Writer() {
    override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
    override fun flush() = Unit
    override fun close() = Unit
}
