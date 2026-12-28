package app.auloud.player.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryShelfTest {
    private val book = BookUiModel(
        id = "harbor", title = "Harbor", author = "Alice", coverPath = null, durationMs = 0,
        progressFraction = null, isMissing = false, bundleDir = "/books/harbor",
        renderState = "none", pdfCoverSource = "/books/harbor/source/book.pdf"
    )

    @Test
    fun compactPhonesAndTwoColumnTablets() {
        assertEquals(1, shelfColumnsFor(360))
        assertEquals(1, shelfColumnsFor(599))
        assertEquals(2, shelfColumnsFor(600))
        assertEquals(2, shelfColumnsFor(1280))
    }

    @Test
    fun searchPreservesVisibleOrderAndMatchesAuthorsAndTitles() {
        val other = book.copy(id = "other", title = "ALICE in the garden", author = null)
        val books = listOf(other, book)
        assertEquals(books, filterBooksByQuery(books, " Alice "))
        assertEquals(listOf(book), filterBooksByQuery(books, "HAR"))
        assertEquals(books, filterBooksByQuery(books, "  "))
        assertTrue(filterBooksByQuery(books, "absent").isEmpty())
    }

    @Test
    fun detailAndShelfUseRealSourceMetadataAndRespectMissingFiles() {
        assertTrue(buildShelfMetadataLine(book.copy(author = null), false).contains("PDF"))
        val details = documentDetailsMetadata(book)
        assertEquals("Harbor", details.displayTitle)
        assertTrue(details.canOpen)
        assertTrue(canTriggerAudioGeneration(book))
        val missing = book.copy(isMissing = true)
        assertTrue(!documentDetailsMetadata(missing).canOpen)
        assertTrue(!canTriggerAudioGeneration(missing))
    }
}
