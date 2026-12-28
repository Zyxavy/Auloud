package app.auloud.player.reader

import android.net.Uri
import android.os.ParcelFileDescriptor
import app.auloud.player.storage.BundleStorage
import io.mockk.mockk
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PdfPageSearchTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeStorage(
        private val opener: (String) -> ParcelFileDescriptor? = { null }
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

    private fun lineGlyphs(
        text: String,
        top: Float = 0.1f,
        bottom: Float = 0.14f,
        startX: Float = 0.1f,
        stepX: Float = 0.01f
    ): List<PdfGlyph> {
        val safeStep = minOf(stepX, (0.95f - startX) / text.length.coerceAtLeast(1))
        var x = startX
        return text.map { ch ->
            if (ch == '\n') {
                PdfGlyph("\n", x, top, x, bottom)
            } else {
                val nextX = (x + safeStep).coerceAtMost(0.99f)
                val glyph = PdfGlyph(ch.toString(), x, top, nextX, bottom)
                x = nextX
                glyph
            }
        }
    }

    private fun pageGlyphs(vararg lines: String): List<PdfGlyph> {
        val out = ArrayList<PdfGlyph>()
        var top = 0.08f
        for ((index, line) in lines.withIndex()) {
            if (index > 0) {
                out.add(PdfGlyph("\n", 0.9f, top - 0.04f, 0.9f, top - 0.01f))
            }
            if (line.isNotEmpty()) {
                out.addAll(lineGlyphs(line, top = top, bottom = top + 0.03f))
            }
            top += 0.05f
        }
        return out
    }

    private fun twoColumnUncertainGlyphs(leftLine: String, rightLine: String): List<PdfGlyph> =
        lineGlyphs(leftLine, top = 0.1f, bottom = 0.14f, startX = 0.08f, stepX = 0.01f) +
            PdfGlyph("\n", 0.45f, 0.1f, 0.45f, 0.14f) +
            lineGlyphs(rightLine, top = 0.1f, bottom = 0.14f, startX = 0.55f, stepX = 0.01f)

    private class FakeSearchDocument(
        val pages: MutableMap<Int, List<PdfGlyph>>,
        override val pageCount: Int,
        override val fingerprint: String = "fp-1",
        var failPages: MutableSet<Int> = mutableSetOf(),
        var securityFailPage: Int? = null,
        var onBeforeExtract: ((Int, () -> Unit) -> Unit)? = null
    ) : PdfPageSearchDocument {
        val extractedPages = mutableListOf<Int>()
        val closedCount = AtomicInteger(0)

        override fun extractPageGlyphs(page: Int, ensureActive: () -> Unit): List<PdfGlyph> {
            ensureActive()
            onBeforeExtract?.invoke(page, ensureActive)
            ensureActive()
            if (securityFailPage == page) {
                throw SecurityException("This PDF does not allow copying or extracting text.")
            }
            extractedPages.add(page)
            if (page in failPages) {
                throw IOException("Damaged page $page")
            }
            return pages[page] ?: emptyList()
        }

        override fun close() {
            closedCount.incrementAndGet()
        }
    }

    private fun source(id: String = "book:demo:sha"): OriginalPdfSource =
        OriginalPdfSource(FakeStorage(), "/books/demo/source/book.pdf", id)

    @Test
    fun searchPageOrderStartsAtCurrentPageAndWrapsCleanly() {
        assertEquals(listOf(3, 4, 5, 1, 2), searchPageOrder(5, 3).toList())
        assertEquals(listOf(1, 2, 3, 4, 5), searchPageOrder(5, 1).toList())
        assertEquals(listOf(5, 1, 2, 3, 4), searchPageOrder(5, 5).toList())
        assertEquals(listOf(5, 1, 2, 3, 4), searchPageOrder(5, 99).toList())
        assertEquals(listOf(1, 2, 3, 4, 5), searchPageOrder(5, 0).toList())
        assertEquals(listOf(1), searchPageOrder(1, 1).toList())
        assertEquals(emptyList<Int>(), searchPageOrder(0, 1).toList())
    }

    @Test
    fun textMatchingHandlesCaseFoldingUnicodeWhitespaceAndSnippets() {
        val text = "Start of text.\n\nThe RED\n\ndoor and \u212Aelvin \u00C4bc glowed softly."
        val doorMatches = findPdfTextMatches(text, "  red   door ")
        assertEquals(1, doorMatches.size)
        val doorRange = doorMatches.single()
        assertEquals("RED\n\ndoor", text.substring(doorRange))
        assertFalse(text[doorRange.first].isWhitespace())

        val snippet = buildPdfSearchSnippet(text, doorRange)
        assertTrue(snippet.text.length <= MAX_PDF_SEARCH_SNIPPET_CHARS + 6)
        assertEquals("RED door", snippet.text.substring(snippet.matchRange))

        assertEquals(1, findPdfTextMatches(text, "kelvin").size)
        assertEquals(1, findPdfTextMatches(text, "\u00e4Bc").size)

        // Long text produces bounded snippet with ellipses and valid highlight range.
        val longText = "a ".repeat(120) + "Lighthouse" + " b".repeat(120)
        val hitRange = findPdfTextMatches(longText, "lighthouse").single()
        val bounded = buildPdfSearchSnippet(longText, hitRange, maxChars = 80)
        assertTrue(bounded.text.startsWith("..."))
        assertTrue(bounded.text.endsWith("..."))
        assertEquals("Lighthouse", bounded.text.substring(bounded.matchRange))

        // Oversized query still yields an in-bounds snippet highlight range.
        val hugeQuery = "word ".repeat(35).trim()
        val hugeRange = findPdfTextMatches(hugeQuery, hugeQuery).single()
        val hugeSnippet = buildPdfSearchSnippet(hugeQuery, hugeRange, maxChars = 64)
        assertTrue(hugeSnippet.matchRange.first in hugeSnippet.text.indices)
        assertTrue(hugeSnippet.matchRange.last in hugeSnippet.matchRange.first..hugeSnippet.text.lastIndex)
    }

    @Test
    fun incrementalSearchStartsFromStartPageAndOpensDocumentOnlyOnce() = runBlocking {
        val doc = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("Page one harbor bell."),
                2 to pageGlyphs("Page two quiet fog."),
                3 to pageGlyphs("Page three harbor light-", "house beacon."),
                4 to pageGlyphs("Page four \uFB01nd the harbor dock.")
            ),
            pageCount = 4
        )
        var openCalls = 0
        val store = PdfPageSearchStore()
        val controller = PdfPageSearchController(
            source = source(),
            initialPageCount = 4,
            startPage = 3,
            backend = PdfPageSearchBackend {
                openCalls++
                doc
            },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )

        controller.search("harbor")
        val state = controller.state.value
        assertEquals(PdfPageSearchStatus.COMPLETED, state.status)
        assertEquals(4, state.totalPages)
        assertEquals(4, state.scannedPages)
        assertEquals(4, state.indexedPages)
        assertEquals(0, state.failedPages)
        assertFalse(state.isPartial)
        assertTrue(state.hasSearchableText)
        assertEquals(listOf(3, 4, 1), state.hits.map { it.page })
        assertEquals(listOf(3, 4, 1, 2), doc.extractedPages)
        assertEquals(1, openCalls)

        // Second query reuses the in-memory index and matches ligatures and dehyphenated wraps.
        doc.extractedPages.clear()
        controller.search("find")
        assertEquals(1, openCalls)
        assertTrue(doc.extractedPages.isEmpty())
        assertEquals(listOf(4), controller.state.value.hits.map { it.page })

        controller.search("lighthouse")
        assertEquals(1, openCalls)
        assertTrue(doc.extractedPages.isEmpty())
        assertEquals(listOf(3), controller.state.value.hits.map { it.page })

        controller.close()
        assertEquals(1, doc.closedCount.get())
    }

    @Test
    fun cancellationProducesPartialStateAndResumeContinuesWithoutRescanning() = runBlocking {
        val enteredPage3 = CompletableDeferred<Unit>()
        val allowPage3 = CompletableDeferred<Unit>()
        var blockPage3 = true
        val doc = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("Alpha lantern on page one."),
                2 to pageGlyphs("Quiet meadow on page two."),
                3 to pageGlyphs("Beta lantern on page three."),
                4 to pageGlyphs("Gamma lantern on page four.")
            ),
            pageCount = 4,
            onBeforeExtract = { page, ensureActive ->
                if (page == 3 && blockPage3) {
                    enteredPage3.complete(Unit)
                    while (!allowPage3.isCompleted) {
                        ensureActive()
                        Thread.sleep(5)
                    }
                }
            }
        )
        var openCalls = 0
        val store = PdfPageSearchStore()
        val controller = PdfPageSearchController(
            source = source(),
            initialPageCount = 4,
            startPage = 1,
            backend = PdfPageSearchBackend {
                openCalls++
                doc
            },
            store = store,
            ioDispatcher = Dispatchers.IO
        )

        val job = launch { controller.search("lantern") }
        enteredPage3.await()
        job.cancelAndJoin()

        val paused = controller.state.value
        assertEquals(PdfPageSearchStatus.PAUSED, paused.status)
        assertTrue(paused.isPartial)
        assertTrue(paused.canResume)
        assertEquals(2, paused.scannedPages)
        assertEquals(2, paused.indexedPages)
        assertEquals(listOf(1), paused.hits.map { it.page })
        assertTrue(pdfSearchStatusText(paused).orEmpty().contains("Paused"))

        // Resuming continues at page 3 without re-opening or re-extracting pages 1..2.
        blockPage3 = false
        allowPage3.complete(Unit)
        controller.resume()

        val completed = controller.state.value
        assertEquals(PdfPageSearchStatus.COMPLETED, completed.status)
        assertFalse(completed.isPartial)
        assertEquals(4, completed.scannedPages)
        assertEquals(4, completed.indexedPages)
        assertEquals(listOf(1, 3, 4), completed.hits.map { it.page })
        assertEquals(listOf(1, 2, 3, 4), doc.extractedPages)
        assertEquals(1, openCalls)

        controller.close()
    }

    @Test
    fun resumableIndexPersistsAcrossReopenAndInvalidatesOnSourceReplacement() = runBlocking {
        val store = PdfPageSearchStore(maxSources = 2)
        val src = source("preview:session-1")
        val doc1 = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("Harbor fog."),
                2 to pageGlyphs("Lighthouse beam.")
            ),
            pageCount = 2,
            fingerprint = "sha-v1"
        )
        val first = PdfPageSearchController(
            source = src,
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { doc1 },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        first.search("harbor")
        first.close()
        assertEquals(listOf(1, 2), doc1.extractedPages)

        // Reopen with same fingerprint: already-indexed pages are reused without extraction.
        val doc1Reopen = FakeSearchDocument(
            pages = doc1.pages,
            pageCount = 2,
            fingerprint = "sha-v1"
        )
        val second = PdfPageSearchController(
            source = src,
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { doc1Reopen },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        assertEquals(2, second.state.value.indexedPages)
        second.search("lighthouse")
        assertTrue(doc1Reopen.extractedPages.isEmpty())
        assertEquals(listOf(2), second.state.value.hits.map { it.page })
        second.close()

        // Reopen after source PDF changed (new fingerprint): stale index is discarded.
        val doc2Replaced = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("Brand new lighthouse text."),
                2 to pageGlyphs("Nothing here.")
            ),
            pageCount = 2,
            fingerprint = "sha-v2"
        )
        val third = PdfPageSearchController(
            source = src,
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { doc2Replaced },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        third.search("lighthouse")
        assertEquals(listOf(1, 2), doc2Replaced.extractedPages)
        assertEquals(listOf(1), third.state.value.hits.map { it.page })
        third.close()

        // Store evicts oldest sources when exceeding maxSources.
        store.put(PdfPageSearchIndex("book:2", "fp-2", 1))
        store.put(PdfPageSearchIndex("book:3", "fp-3", 1))
        assertEquals(2, store.size())
        assertNull(store.getIfMatching("preview:session-1", "sha-v2", 2))
    }

    @Test
    fun boundedMemoryEvictsTextAndFiltersWithoutFalseNegatives() = runBlocking {
        val pages = mutableMapOf<Int, List<PdfGlyph>>()
        for (p in 1..6) {
            val body = if (p == 2) "Unique compass needle on page two." else "Filler content number $p repeated."
            pages[p] = pageGlyphs(body)
        }
        val doc = FakeSearchDocument(pages = pages, pageCount = 6, fingerprint = "bounded-fp")
        val store = PdfPageSearchStore()

        // Tight text cache evicts page 2 text while trigram filters stay within budget and skip non-candidates.
        val textBounded = PdfPageSearchController(
            source = source("book:bounded-text"),
            initialPageCount = 6,
            startPage = 1,
            backend = PdfPageSearchBackend { doc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined,
            maxFilterBytes = 512 * 6,
            maxCachedChars = 60
        )
        textBounded.search("compass")
        assertEquals(listOf(2), textBounded.state.value.hits.map { it.page })
        val retainedTextIndex = checkNotNull(store.getIfMatching("book:bounded-text", "bounded-fp", 6))
        assertTrue(retainedTextIndex.cachedTextChars() <= 60)
        assertTrue(retainedTextIndex.retainedFilterBytes() <= 512 * 6)

        doc.extractedPages.clear()
        textBounded.search("compass")
        assertEquals(listOf(2), textBounded.state.value.hits.map { it.page })
        assertEquals(listOf(2), doc.extractedPages)
        textBounded.close()

        // Tight filter cap also bounds filter bytes and still produces zero false negatives.
        val filterBounded = PdfPageSearchController(
            source = source("book:bounded-filter"),
            initialPageCount = 6,
            startPage = 1,
            backend = PdfPageSearchBackend { doc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined,
            maxFilterBytes = 512 * 2,
            maxCachedChars = 60
        )
        filterBounded.search("compass")
        val retainedFilterIndex = checkNotNull(store.getIfMatching("book:bounded-filter", "bounded-fp", 6))
        assertTrue(retainedFilterIndex.retainedFilterBytes() <= 512 * 2)
        assertTrue(retainedFilterIndex.cachedTextChars() <= 60)
        filterBounded.search("compass")
        assertEquals(listOf(2), filterBounded.state.value.hits.map { it.page })
        filterBounded.close()
    }

    @Test
    fun distinguishesScanEmptyNoMatchesPartialFailuresAndRetryReusesGoodPages() = runBlocking {
        val store = PdfPageSearchStore()

        // 1. Scanned / image-only PDF: no searchable text.
        val scanDoc = FakeSearchDocument(pages = mutableMapOf(1 to emptyList(), 2 to emptyList()), pageCount = 2)
        val scanController = PdfPageSearchController(
            source = source("book:scan"),
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { scanDoc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        scanController.search("harbor")
        assertEquals(PdfPageSearchStatus.COMPLETED, scanController.state.value.status)
        assertFalse(scanController.state.value.hasSearchableText)
        assertFalse(scanController.state.value.isPartial)
        assertEquals("This PDF has no searchable text.", pdfSearchStatusText(scanController.state.value))
        scanController.close()

        // 2. Searchable PDF with no matches.
        val cleanDoc = FakeSearchDocument(
            pages = mutableMapOf(1 to pageGlyphs("Calm sea."), 2 to pageGlyphs("Clear sky.")),
            pageCount = 2
        )
        val cleanController = PdfPageSearchController(
            source = source("book:clean"),
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { cleanDoc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        cleanController.search("volcano")
        assertEquals(PdfPageSearchStatus.COMPLETED, cleanController.state.value.status)
        assertTrue(cleanController.state.value.hasSearchableText)
        assertFalse(cleanController.state.value.isPartial)
        assertEquals("No matches in 2 pages.", pdfSearchStatusText(cleanController.state.value))
        cleanController.close()

        // 3. Partial failure on one damaged page, then retry re-extracts ONLY the failed page.
        val partialDoc = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("Harbor morning."),
                2 to pageGlyphs("Harbor evening."),
                3 to pageGlyphs("Quiet dusk.")
            ),
            pageCount = 3,
            failPages = mutableSetOf(2)
        )
        val partialController = PdfPageSearchController(
            source = source("book:partial"),
            initialPageCount = 3,
            startPage = 1,
            backend = PdfPageSearchBackend { partialDoc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        partialController.search("harbor")
        val afterFail = partialController.state.value
        assertEquals(PdfPageSearchStatus.COMPLETED, afterFail.status)
        assertTrue(afterFail.isPartial)
        assertTrue(afterFail.canRetry)
        assertEquals(1, afterFail.failedPages)
        assertEquals(listOf(1), afterFail.hits.map { it.page })
        assertTrue(pdfSearchStatusText(afterFail).orEmpty().contains("Partial results"))

        partialDoc.failPages.clear()
        partialDoc.extractedPages.clear()
        partialController.retry()
        val afterRetry = partialController.state.value
        assertEquals(PdfPageSearchStatus.COMPLETED, afterRetry.status)
        assertFalse(afterRetry.isPartial)
        assertFalse(afterRetry.canRetry)
        assertEquals(0, afterRetry.failedPages)
        assertEquals(listOf(1, 2), afterRetry.hits.map { it.page })
        assertEquals(listOf(2), partialDoc.extractedPages)
        partialController.close()

        // 4. All pages fail: never looks like "No matches" or "no searchable text".
        val allFailDoc = FakeSearchDocument(
            pages = mutableMapOf(),
            pageCount = 2,
            failPages = mutableSetOf(1, 2)
        )
        val allFailController = PdfPageSearchController(
            source = source("book:allfail"),
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { allFailDoc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        allFailController.search("anything")
        assertEquals(2, allFailController.state.value.failedPages)
        assertEquals("Could not search any of the 2 pages.", pdfSearchStatusText(allFailController.state.value))
        allFailController.close()
    }

    @Test
    fun enforcesExtractionPermissionsAndOpenFailureRetry() = runBlocking {
        val store = PdfPageSearchStore()

        // Permission denied on open invalidates any prior retained index.
        store.put(PdfPageSearchIndex("book:locked", "old", 2))
        val locked = PdfPageSearchController(
            source = source("book:locked"),
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { throw SecurityException("This PDF does not allow copying or extracting text.") },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        locked.search("word")
        assertEquals(PdfPageSearchStatus.PERMISSION_DENIED, locked.state.value.status)
        assertFalse(locked.state.value.canRetry)
        assertNull(store.getIfMatching("book:locked", "old", 2))
        locked.close()

        // Permission denied mid-scan also aborts immediately as PERMISSION_DENIED.
        val midLockedDoc = FakeSearchDocument(
            pages = mutableMapOf(1 to pageGlyphs("Alpha"), 2 to pageGlyphs("Beta")),
            pageCount = 2,
            securityFailPage = 2
        )
        val midLocked = PdfPageSearchController(
            source = source("book:midlocked"),
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { midLockedDoc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        midLocked.search("alpha")
        assertEquals(PdfPageSearchStatus.PERMISSION_DENIED, midLocked.state.value.status)
        assertTrue(midLocked.state.value.hits.isEmpty())
        midLocked.close()

        // Open IOException produces FAILED with retry; retry succeeds once source recovers.
        var failOpen = true
        val okDoc = FakeSearchDocument(pages = mutableMapOf(1 to pageGlyphs("Recovered lighthouse.")), pageCount = 1)
        val flaky = PdfPageSearchController(
            source = source("book:flaky"),
            initialPageCount = 1,
            startPage = 1,
            backend = PdfPageSearchBackend {
                if (failOpen) throw IOException("Temporary read error")
                okDoc
            },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )
        flaky.search("lighthouse")
        assertEquals(PdfPageSearchStatus.FAILED, flaky.state.value.status)
        assertTrue(flaky.state.value.canRetry)

        failOpen = false
        flaky.retry()
        assertEquals(PdfPageSearchStatus.COMPLETED, flaky.state.value.status)
        assertEquals(listOf(1), flaky.state.value.hits.map { it.page })
        flaky.close()
    }

    @Test
    fun resultLimitMarksLimitedOnlyWhenAdditionalMatchExists() = runBlocking {
        val doc = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("Bell one. Bell two."),
                2 to pageGlyphs("Bell three."),
                3 to pageGlyphs("Quiet page.")
            ),
            pageCount = 3
        )
        val store = PdfPageSearchStore()
        val exactCap = PdfPageSearchController(
            source = source("book:cap-exact"),
            initialPageCount = 3,
            startPage = 1,
            backend = PdfPageSearchBackend { doc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined,
            maxResults = 3
        )
        exactCap.search("bell")
        assertEquals(3, exactCap.state.value.hits.size)
        assertFalse(exactCap.state.value.limited)
        assertFalse(exactCap.state.value.isPartial)
        exactCap.close()

        val overCap = PdfPageSearchController(
            source = source("book:cap-over"),
            initialPageCount = 3,
            startPage = 1,
            backend = PdfPageSearchBackend { doc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined,
            maxResults = 2
        )
        overCap.search("bell")
        assertEquals(2, overCap.state.value.hits.size)
        assertTrue(overCap.state.value.limited)
        assertTrue(overCap.state.value.isPartial)
        assertTrue(pdfSearchStatusText(overCap.state.value).orEmpty().contains("first 2 matches"))
        overCap.close()
    }

    @Test
    fun verifyHitProducesVerifiedJumpAndPlayPassageAndRejectsUncertainOrStaleResults() = runBlocking {
        val doc = FakeSearchDocument(
            pages = mutableMapOf(
                1 to pageGlyphs("First sentence. Harbor bell rings clearly."),
                2 to twoColumnUncertainGlyphs("Harbor left.", "Harbor right.")
            ),
            pageCount = 2
        )
        val store = PdfPageSearchStore()
        val controller = PdfPageSearchController(
            source = source("book:verify"),
            initialPageCount = 2,
            startPage = 1,
            backend = PdfPageSearchBackend { doc },
            store = store,
            ioDispatcher = Dispatchers.Unconfined
        )

        controller.search("harbor")
        val hits = controller.state.value.hits
        assertEquals(3, hits.size)

        // Clean reading order page: verified for BOTH jump and explicit Play.
        val page1Hit = hits.first { it.page == 1 }
        val verified1 = controller.verifyHit(page1Hit)
        assertTrue(verified1 is PdfSearchVerification.Verified)
        val ok1 = verified1 as PdfSearchVerification.Verified
        assertEquals(1, ok1.page)
        assertEquals("Harbor", ok1.selection.text.substring(ok1.matchRange))
        assertNotNull(ok1.passage)
        assertSame(ok1.selection, ok1.passage?.selection)
        assertEquals(ok1.matchRange.first, ok1.passage?.offset)

        // A verified local hit remains playable on a mixed-layout page.
        val page2Hit = hits.first { it.page == 2 }
        assertTrue(page2Hit.uncertainOrder)
        val verified2 = controller.verifyHit(page2Hit)
        assertTrue(verified2 is PdfSearchVerification.Verified)
        val ok2 = verified2 as PdfSearchVerification.Verified
        assertEquals(2, ok2.page)
        assertTrue(ok2.selection.uncertain)
        assertEquals(ok2.matchRange.first, ok2.passage?.offset)

        // Mutating the underlying page text causes verification to fail as Stale and invalidate store.
        doc.pages[1] = pageGlyphs("Completely different text now.")
        val staleHit = page1Hit.copy(pageTextHash = "outdated-hash")
        val stale = controller.verifyHit(staleHit)
        assertTrue(stale is PdfSearchVerification.Stale)
        assertNull(store.getIfMatching("book:verify", "fp-1", 2))

        // Revoked permission during verification fails as PermissionDenied.
        doc.securityFailPage = 1
        val denied = controller.verifyHit(page1Hit.copy(pageTextHash = "other-hash"))
        assertTrue(denied is PdfSearchVerification.PermissionDenied)

        controller.close()
    }

    @Test
    fun openSearchDocumentWithAlwaysDeletesTempCopyOnFailureCancellationAndClose(): Unit = runBlocking {
        val descriptor = mockk<ParcelFileDescriptor>()
        val storage = FakeStorage { descriptor }
        val src = OriginalPdfSource(storage, "/books/test/source/book.pdf")

        // Missing descriptor throws IOException cleanly.
        assertThrows(IOException::class.java) {
            runBlocking {
                openSearchDocumentWith(
                    source = OriginalPdfSource(FakeStorage { null }, "/missing.pdf"),
                    copyWithDigest = { error("must not copy") },
                    initResources = {},
                    openFile = { _, _ -> error("must not open") }
                )
            }
        }

        // SecurityException while opening PDF deletes the temp copy.
        val lockedFile = temp.newFile("locked.pdf")
        assertThrows(SecurityException::class.java) {
            runBlocking {
                openSearchDocumentWith(
                    source = src,
                    copyWithDigest = { CachedSearchPdf(lockedFile, "sha-locked") },
                    initResources = {},
                    openFile = { _, _ -> throw SecurityException("copy denied") }
                )
            }
        }
        assertFalse(lockedFile.exists())

        // Cancellation before open deletes the temp copy.
        val cancelledFile = temp.newFile("cancelled.pdf")
        assertThrows(CancellationException::class.java) {
            runBlocking {
                openSearchDocumentWith(
                    source = src,
                    copyWithDigest = {
                        cancel("user dismissed")
                        CachedSearchPdf(cancelledFile, "sha-cancel")
                    },
                    initResources = {},
                    openFile = { _, _ -> error("must not open after cancel") }
                )
            }
        }
        assertFalse(cancelledFile.exists())

        // Pre-cancelled coroutine never opens descriptor.
        val cancelledJob = Job().apply { cancel() }
        val preCancelStorage = FakeStorage { descriptor }
        assertThrows(CancellationException::class.java) {
            runBlocking(cancelledJob) {
                openSearchDocumentWith(
                    source = OriginalPdfSource(preCancelStorage, "/books/test.pdf"),
                    copyWithDigest = { error("must not copy") },
                    initResources = {},
                    openFile = { _, _ -> error("must not open") }
                )
            }
        }
        assertEquals(0, preCancelStorage.openCalls)

        // Successful open hands ownership to document; closing deletes the temp copy.
        val okFile = temp.newFile("ok.pdf")
        val opened = openSearchDocumentWith(
            source = src,
            copyWithDigest = { CachedSearchPdf(okFile, "sha-ok") },
            initResources = {},
            openFile = { file, sha ->
                assertEquals(okFile, file)
                assertEquals("sha-ok", sha)
                object : PdfPageSearchDocument {
                    override val pageCount: Int = 1
                    override val fingerprint: String = sha
                    override fun extractPageGlyphs(page: Int, ensureActive: () -> Unit): List<PdfGlyph> = emptyList()
                    override fun close() {
                        file.delete()
                    }
                }
            }
        )
        assertTrue(okFile.exists())
        opened.close()
        assertFalse(okFile.exists())
    }
}
