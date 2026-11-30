package app.auloud.player.ingest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * PDF1: the [PdfBook] contract over an in-memory fake (the PdfBox
 * adapter needs a real Android context, so plain JVM tests never touch
 * it; device acceptance proves the real path). Pins page counts,
 * per-page text, metadata and the out-of-range refusal the pipeline
 * relies on.
 */
class PdfTextTest {

    @Test
    fun pagesReadSeparately() {
        FakePdfBook(listOf("First page words.", "Second page words.")).use { book ->
            assertEquals(2, book.pageCount)
            assertEquals("Tiny PDF", book.title)
            assertEquals("First page words.", book.pageText(1))
            assertEquals("Second page words.", book.pageText(2))
            try {
                book.pageText(3)
                fail("page 3 must refuse")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun blankPagesReadEmpty() {
        FakePdfBook(listOf("", "Words.")).use { book ->
            assertEquals("", book.pageText(1))
            assertTrue(book.pageText(2).isNotBlank())
        }
    }

    @Test
    fun splitPageMarks_keepsPageBoundariesWhenAPageHasNoMarker() {
        // PdfBox skips a page without content: page 22 never writes its marker.
        val text = "@@AULOUD-PAGE-21@@ first\n@@AULOUD-PAGE-23@@ third \n"
        assertEquals(listOf("first", "", "third"), splitPageMarks(text, 21, 23))
    }

    @Test
    fun oversizePdfIsRefusedBeforeLoad() {
        assertNull(checkPdfSize(MAX_PDF_BYTES))
        val refusal = checkPdfSize(MAX_PDF_BYTES + 1)
        assertNotNull("one byte over the cap must be refused", refusal)
        assertTrue("must say too large, got: $refusal", refusal!!.contains("too large (max 100 MB)"))
    }
}
