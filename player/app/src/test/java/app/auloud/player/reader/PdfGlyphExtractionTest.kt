package app.auloud.player.reader

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.auloud.player.storage.BundleStorage
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PdfGlyphExtractionTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeStorage(
        private val opener: (String) -> ParcelFileDescriptor?
    ) : BundleStorage {
        var openCalls = 0
        override fun listBundleDirs(root: String): List<String> = emptyList()
        override fun readText(path: String): String = throw IOException("unused")
        override fun exists(path: String): Boolean = true
        override fun audioUri(bundleDir: String, relPath: String): Uri = throw UnsupportedOperationException()
        override fun coverUri(bundleDirPath: String, coverRel: String): String? = null
        override fun openReadDescriptor(path: String): ParcelFileDescriptor? {
            openCalls++
            return opener(path)
        }
    }

    private fun extractedLine(
        text: String,
        startX: Float,
        pdfY: Float,
        cropWidth: Float = 612f,
        cropHeight: Float = 792f,
        pageRotation: Int = 0,
        charWidth: Float = 8f,
        height: Float = 8.09f,
        spaceWidth: Float = 4f
    ): List<PdfExtractedPosition> {
        var cursor = startX
        return text.map { ch ->
            val advance = if (ch == ' ') spaceWidth else charWidth
            val bounds = requireNotNull(
                normalizeGlyphBounds(
                    startX = cursor,
                    startY = pdfY,
                    endX = cursor + advance,
                    endY = pdfY,
                    ascentDx = 0f,
                    ascentDy = 14f,
                    height = height,
                    cropWidth = cropWidth,
                    cropHeight = cropHeight,
                    pageRotation = pageRotation
                )
            )
            val pos = PdfExtractedPosition(
                text = ch.toString(),
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom,
                dir = 0f,
                dirX = cursor,
                dirY = cropHeight - pdfY,
                dirWidth = advance,
                dirHeight = height,
                spaceWidth = spaceWidth
            )
            cursor += advance
            pos
        }
    }

    @Test
    fun normalizeGlyphBoundsMatchesPdfPlacementForStandardCroppedAndRotatedPages() {
        // Page 1: standard 612x792 unrotated page.
        val standard = requireNotNull(
            normalizeGlyphBounds(
                startX = 72f, startY = 700f, endX = 82f, endY = 700f,
                ascentDx = 0f, ascentDy = 14f, height = 10f,
                cropWidth = 612f, cropHeight = 792f, pageRotation = 0
            )
        )
        assertEquals(72f / 612f, standard.left, 1e-5f)
        assertEquals((792f - 710f) / 792f, standard.top, 1e-5f)
        assertEquals(82f / 612f, standard.right, 1e-5f)
        assertEquals((792f - 700f) / 792f, standard.bottom, 1e-5f)

        // Page 2 from PDF1 BaselineBooks: MediaBox [0 0 540 840], /Rotate 90, horizontal text matrix.
        val rotated90 = requireNotNull(
            normalizeGlyphBounds(
                startX = 72f, startY = 700f, endX = 82f, endY = 700f,
                ascentDx = 0f, ascentDy = 14f, height = 10f,
                cropWidth = 540f, cropHeight = 840f, pageRotation = 90
            )
        )
        assertEquals(700f / 840f, rotated90.left, 1e-5f)
        assertEquals(72f / 540f, rotated90.top, 1e-5f)
        assertEquals(710f / 840f, rotated90.right, 1e-5f)
        assertEquals(82f / 540f, rotated90.bottom, 1e-5f)

        // Page 3 from PDF1 BaselineBooks: CropBox [36 48 552 744] (516x696), PDFBox shifts by (-36, -48).
        val cropped = requireNotNull(
            normalizeGlyphBounds(
                startX = 72f - 36f, startY = 700f - 48f, endX = 82f - 36f, endY = 700f - 48f,
                ascentDx = 0f, ascentDy = 14f, height = 10f,
                cropWidth = 516f, cropHeight = 696f, pageRotation = 0
            )
        )
        assertEquals(36f / 516f, cropped.left, 1e-5f)
        assertEquals((696f - 662f) / 696f, cropped.top, 1e-5f)
        assertEquals(46f / 516f, cropped.right, 1e-5f)
        assertEquals((696f - 652f) / 696f, cropped.bottom, 1e-5f)
    }

    @Test
    fun normalizeGlyphBoundsHandles180And270AndLandscapeRotatedText() {
        // Landscape page (/Rotate 90) with text drawn using 0 1 -1 0 so it reads LTR on screen.
        val landscape90 = requireNotNull(
            normalizeGlyphBounds(
                startX = 100f, startY = 200f, endX = 100f, endY = 212f,
                ascentDx = -14f, ascentDy = 0f, height = 10f,
                cropWidth = 540f, cropHeight = 840f, pageRotation = 90
            )
        )
        assertEquals(200f / 840f, landscape90.left, 1e-5f)
        assertEquals(212f / 840f, landscape90.right, 1e-5f)
        assertEquals(90f / 540f, landscape90.top, 1e-5f)
        assertEquals(100f / 540f, landscape90.bottom, 1e-5f)

        // 180-degree rotated page.
        val rotated180 = requireNotNull(
            normalizeGlyphBounds(
                startX = 100f, startY = 200f, endX = 110f, endY = 200f,
                ascentDx = 0f, ascentDy = 12f, height = 10f,
                cropWidth = 600f, cropHeight = 800f, pageRotation = 180
            )
        )
        assertEquals((600f - 110f) / 600f, rotated180.left, 1e-5f)
        assertEquals((600f - 100f) / 600f, rotated180.right, 1e-5f)
        assertEquals(200f / 800f, rotated180.top, 1e-5f)
        assertEquals(210f / 800f, rotated180.bottom, 1e-5f)

        // 270-degree rotated page (also checks negative rotation normalization -90 == 270).
        val rotated270 = requireNotNull(
            normalizeGlyphBounds(
                startX = 100f, startY = 200f, endX = 110f, endY = 200f,
                ascentDx = 0f, ascentDy = 12f, height = 10f,
                cropWidth = 500f, cropHeight = 800f, pageRotation = -90
            )
        )
        assertEquals((800f - 210f) / 800f, rotated270.left, 1e-5f)
        assertEquals((800f - 200f) / 800f, rotated270.right, 1e-5f)
        assertEquals((500f - 110f) / 500f, rotated270.top, 1e-5f)
        assertEquals((500f - 100f) / 500f, rotated270.bottom, 1e-5f)
    }

    @Test
    fun normalizeGlyphBoundsClampsOutOfRangeAndRejectsInvalidInputs() {
        val clamped = requireNotNull(
            normalizeGlyphBounds(
                startX = -20f, startY = 810f, endX = 640f, endY = 810f,
                ascentDx = 0f, ascentDy = 10f, height = 20f,
                cropWidth = 600f, cropHeight = 800f, pageRotation = 0
            )
        )
        assertEquals(PdfNormalizedRect(0f, 0f, 1f, 0f), clamped)
        assertNull(normalizeGlyphBounds(0f, 0f, 10f, 0f, 0f, 10f, 10f, 0f, 800f, 0))
        assertNull(normalizeGlyphBounds(Float.NaN, 0f, 10f, 0f, 0f, 10f, 10f, 600f, 800f, 0))
        assertEquals(0, normalizePdfRotation(360))
        assertEquals(90, normalizePdfRotation(450))
        assertEquals(270, normalizePdfRotation(-90))
        assertEquals(0, normalizePdfRotation(45))
    }

    @Test
    fun orderPageGlyphsKeepsRotatedWideLettersIntactWithoutWordSplit() {
        // Reproduces PDF1 rotated page 2 where 'P' advance (9.34pt) exceeds Helvetica height (8.09pt).
        val line1 = extractedLine(
            text = "Page 2 harbor",
            startX = 72f,
            pdfY = 700f,
            cropWidth = 540f,
            cropHeight = 840f,
            pageRotation = 90,
            charWidth = 9.34f,
            height = 8.09f
        )
        val line2 = extractedLine(
            text = "Second line",
            startX = 72f,
            pdfY = 676f,
            cropWidth = 540f,
            cropHeight = 840f,
            pageRotation = 90,
            charWidth = 9.34f,
            height = 8.09f
        )
        val glyphs = orderPageGlyphs(listOf(line1 + line2), pageRotation = 90)
        assertEquals("Page 2 harbor\nSecond line", glyphs.joinToString("") { it.text })
        val newline = glyphs.single { it.text == "\n" }
        val beforeNewline = glyphs[glyphs.indexOf(newline) - 1]
        assertEquals(beforeNewline.bottom, newline.top, 1e-5f)
        assertEquals(beforeNewline.bottom, newline.bottom, 1e-5f)
        assertTrue(glyphs.all { it.left in 0f..1f && it.right in it.left..1f && it.top in 0f..1f && it.bottom in it.top..1f })

        // Synthetic space on a 90-degree rotated page spans the vertical gap between words.
        val rotWord1 = extractedLine("Page", startX = 72f, pdfY = 700f, cropWidth = 540f, cropHeight = 840f, pageRotation = 90)
        val rotWord2 = extractedLine("two", startX = 120f, pdfY = 700f, cropWidth = 540f, cropHeight = 840f, pageRotation = 90)
        val rotWithGap = orderPageGlyphs(listOf(rotWord1 + rotWord2), pageRotation = 90)
        assertEquals("Page two", rotWithGap.joinToString("") { it.text })
        val rotSpace = rotWithGap[4]
        assertEquals(" ", rotSpace.text)
        assertEquals(rotWithGap[3].bottom, rotSpace.top, 1e-5f)
        assertEquals(rotWithGap[5].top, rotSpace.bottom, 1e-5f)
    }

    @Test
    fun orderPageGlyphsInsertsSyntheticSpacesAndPreservesColumnsAndHyphenation() {
        // Two words separated by a positioning gap (no explicit space glyph) on line 1,
        // then hyphenated wrap and two columns in content-stream order.
        val word1 = extractedLine("Harbor", startX = 72f, pdfY = 700f)
        val word2 = extractedLine("bell", startX = 132f, pdfY = 700f)
        val col1Line1 = extractedLine("Column 1 light-", startX = 72f, pdfY = 640f)
        val col1Line2 = extractedLine("house at noon.", startX = 72f, pdfY = 616f)
        val col2Line1 = extractedLine("Column 2 here.", startX = 320f, pdfY = 640f)
        val col2Line2 = extractedLine("Ferry arrives.", startX = 320f, pdfY = 616f)

        val glyphs = orderPageGlyphs(listOf(word1 + word2 + col1Line1 + col1Line2 + col2Line1 + col2Line2))
        assertEquals(
            "Harbor bell\nColumn 1 light-\nhouse at noon.\nColumn 2 here.\nFerry arrives.",
            glyphs.joinToString("") { it.text }
        )

        val syntheticSpace = glyphs[6]
        assertEquals(" ", syntheticSpace.text)
        assertEquals(glyphs[5].right, syntheticSpace.left, 1e-5f)
        assertEquals(glyphs[7].left, syntheticSpace.right, 1e-5f)

        // Multiple articles (thread beads) and same-Y backward column jump both emit newlines.
        val rightCol = extractedLine("Right", startX = 320f, pdfY = 640f)
        val leftCol = extractedLine("Left", startX = 72f, pdfY = 640f)
        assertEquals("Right\nLeft", orderPageGlyphs(listOf(rightCol + leftCol)).joinToString("") { it.text })
        assertEquals("Right\nLeft", orderPageGlyphs(listOf(rightCol, leftCol)).joinToString("") { it.text })
    }

    @Test
    fun orderPageGlyphsReturnsEmptyForScansAndWhitespaceOnlyAndRespectsBoundsAndCancellation() {
        assertEquals(emptyList<PdfGlyph>(), orderPageGlyphs(emptyList()))
        assertEquals(emptyList<PdfGlyph>(), orderPageGlyphs(listOf(extractedLine("   ", 72f, 700f))))

        val many = extractedLine("abcdefghij", 72f, 700f)
        assertThrows(IOException::class.java) { orderPageGlyphs(listOf(many), maxGlyphs = 4) }

        var seen = 0
        assertThrows(CancellationException::class.java) {
            orderPageGlyphs(listOf(many)) {
                if (++seen == 3) throw CancellationException("cancelled")
            }
        }
    }

    @Test
    fun normalizeGlyphTextExpandsPresentationLigaturesAndNormalizesCarriageReturns() {
        assertEquals("fi", normalizeGlyphText("\uFB01"))
        assertEquals("fl", normalizeGlyphText("\uFB02"))
        assertEquals("ffi", normalizeGlyphText("\uFB03"))
        assertEquals("a\nb\nc", normalizeGlyphText("a\r\nb\rc"))
        assertEquals("“quoted”", normalizeGlyphText("“quoted”"))
    }

    @Test
    fun requireExtractionPermittedEnforcesCopyPermission() {
        assertThrows(SecurityException::class.java) { requireExtractionPermitted(null) }
        requireExtractionPermitted(AccessPermission.getOwnerAccessPermission())
        requireExtractionPermitted(AccessPermission())

        val denied = AccessPermission().apply {
            setCanExtractContent(false)
            setCanExtractForAccessibility(true)
        }
        assertThrows(SecurityException::class.java) {
            requireExtractionPermitted(denied)
        }
    }

    @Test
    fun extractPdfGlyphsValidatesPageAndPropagatesSecurityAndMissingSourceErrors(): Unit = runBlocking {
        val context = mockk<Context>()
        val storage = FakeStorage { null }
        val source = OriginalPdfSource(storage, "book/source/book.pdf")

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { extractPdfGlyphs(context, source, 0) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { extractPdfGlyphs(context, source, -3) }
        }
        val cancelledJob = Job().apply { cancel() }
        assertThrows(CancellationException::class.java) {
            runBlocking(cancelledJob) { extractPdfGlyphs(context, source, 1) }
        }
        assertEquals(0, storage.openCalls)

        assertThrows(IOException::class.java) {
            runBlocking { extractPdfGlyphs(context, source, 1) }
        }
        assertEquals(1, storage.openCalls)

        val deniedStorage = FakeStorage { throw SecurityException("SAF grant revoked") }
        assertThrows(SecurityException::class.java) {
            runBlocking { extractPdfGlyphs(context, OriginalPdfSource(deniedStorage, "content://doc"), 1) }
        }
    }

    @Test
    fun extractPdfGlyphsAlwaysDeletesTempCopyOnSuccessScanErrorAndCancellation(): Unit = runBlocking {
        val context = mockk<Context>()
        val descriptor = mockk<ParcelFileDescriptor>()
        val storage = FakeStorage { descriptor }
        val source = OriginalPdfSource(storage, "book/source/book.pdf")

        // Success cleans up temp copy.
        val okTemp = temp.newFile("ok.pdf")
        val expected = listOf(PdfGlyph("A", 0.1f, 0.1f, 0.2f, 0.2f))
        val actual = extractPdfGlyphsWith(
            context = context,
            source = source,
            page = 2,
            cacheFile = { _, _ -> okTemp },
            initResources = {},
            extractFile = { file, page, _ ->
                assertEquals(okTemp, file)
                assertEquals(2, page)
                expected
            }
        )
        assertEquals(expected, actual)
        assertFalse(okTemp.exists())

        // Scan returns empty list and cleans up temp copy.
        val scanTemp = temp.newFile("scan.pdf")
        val scan = extractPdfGlyphsWith(
            context = context,
            source = source,
            page = 7,
            cacheFile = { _, _ -> scanTemp },
            initResources = {},
            extractFile = { _, _, _ -> emptyList() }
        )
        assertTrue(scan.isEmpty())
        assertFalse(scanTemp.exists())

        // SecurityException and IOException propagate and clean up temp copy.
        val deniedTemp = temp.newFile("denied.pdf")
        assertThrows(SecurityException::class.java) {
            runBlocking {
                extractPdfGlyphsWith(
                    context = context,
                    source = source,
                    page = 1,
                    cacheFile = { _, _ -> deniedTemp },
                    initResources = {},
                    extractFile = { _, _, _ -> throw SecurityException("copy denied") }
                )
            }
        }
        assertFalse(deniedTemp.exists())

        val damagedTemp = temp.newFile("damaged.pdf")
        assertThrows(IOException::class.java) {
            runBlocking {
                extractPdfGlyphsWith(
                    context = context,
                    source = source,
                    page = 19,
                    cacheFile = { _, _ -> damagedTemp },
                    initResources = {},
                    extractFile = { _, _, _ -> throw IOException("corrupt flate stream") }
                )
            }
        }
        assertFalse(damagedTemp.exists())

        // Cancellation after copy still deletes temp copy.
        val cancelledTemp = temp.newFile("cancelled.pdf")
        assertThrows(CancellationException::class.java) {
            runBlocking {
                extractPdfGlyphsWith(
                    context = context,
                    source = source,
                    page = 900,
                    cacheFile = { _, _ ->
                        cancel("page fling")
                        cancelledTemp
                    },
                    initResources = {},
                    extractFile = { _, _, _ -> error("must not run after cancel") }
                )
            }
        }
        assertFalse(cancelledTemp.exists())
    }
}
