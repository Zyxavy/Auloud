package app.auloud.player.reader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfSelectionsTest {
    @Test
    fun cancelledViewerCannotOverlapItsReplacementDuringOpen() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = Document()
        val old = PdfSelections {
            entered.complete(Unit)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
            first
        }
        val next = PdfSelections { Document() }
        val task = async { old.page(1) }
        withTimeout(3000) { entered.await() }
        task.cancel()
        val replacement = async { next.page(1) }
        try {
            kotlinx.coroutines.delay(60)
            assertTrue(!replacement.isCompleted)
        } finally {
            release.complete(Unit)
        }
        task.join()
        old.close()
        assertEquals(1, first.closes)
        withTimeout(3000) { replacement.await() }
        next.close()
    }

    private open class Document : PdfPageSearchDocument {
        override val pageCount = 3
        override val fingerprint = "test"
        val reads = mutableListOf<Int>()
        var closes = 0
        override fun extractPageGlyphs(page: Int, ensureActive: () -> Unit): List<PdfGlyph> {
            ensureActive()
            reads.add(page)
            return emptyList()
        }
        override fun close() { closes++ }
    }

    @Test
    fun prepareVisiblePagesBeforeOneNeighborAndStayWithinTheDocument() {
        assertEquals(emptyList<Int>(), pdfWarmPages(emptySet(), 10))
        assertEquals(listOf(1), pdfWarmPages(setOf(1), 1))
        assertEquals(listOf(4, 5), pdfWarmPages(setOf(4), 10))
        assertEquals(listOf(10, 9), pdfWarmPages(setOf(10), 10))
        assertEquals(listOf(4, 5), pdfWarmPages(setOf(4, 5, 6), 10))
    }

    @Test
    fun cachedPressBypassesExtractionAndUncachedPressPreemptsNeighbor() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val doc = object : Document() {
            override fun extractPageGlyphs(page: Int, ensureActive: () -> Unit): List<PdfGlyph> {
                if (page == 2) {
                    started.complete(Unit)
                    while (true) {
                        ensureActive()
                        Thread.sleep(1)
                    }
                }
                return super.extractPageGlyphs(page, ensureActive)
            }
        }
        val selections = PdfSelections { doc }
        try {
            val first = selections.page(1)
            withTimeout(3000) {
                val warm = async { selections.warm(2) }
                started.await()
                assertSame(first, selections.page(1))
                selections.warm(3, pressed = true)
                warm.await()
                assertSame(selections.cached(3), selections.page(3))
                assertEquals(listOf(1, 3), doc.reads)
            }
        } finally {
            selections.close()
        }
    }

    @Test
    fun warmAndPressShareOneDocumentAndKeepTwoRecentPages() = runBlocking {
        val doc = Document()
        var opens = 0
        val selections = PdfSelections { opens++; doc }
        assertEquals(0, opens)
        val warm = async { selections.warm(1) }
        val first = selections.page(1)
        warm.await()
        selections.page(2)
        assertSame(first, selections.page(1))
        selections.page(3)
        selections.page(2)
        assertEquals(listOf(1, 2, 3, 2), doc.reads)
        selections.close()
        selections.close()
        assertEquals(1, doc.closes)
        assertTrue(runCatching { selections.page(1) }.exceptionOrNull() is CancellationException)
        assertEquals(1, opens)
    }

    @Test
    fun cancelledWarmReleasesLockAndPermissionFailureReachesPress() = runBlocking {
        val opening = CompletableDeferred<Unit>()
        val pending = CompletableDeferred<Document>()
        var attempts = 0
        val selections = PdfSelections {
            if (++attempts == 1) {
                opening.complete(Unit)
                pending.await()
            } else throw SecurityException()
        }
        val warm = async { selections.warm(1) }
        opening.await()
        warm.cancelAndJoin()
        selections.warm(1)
        assertTrue(runCatching { selections.page(1) }.exceptionOrNull() is SecurityException)
        assertEquals(3, attempts)
        selections.close()
    }
}
