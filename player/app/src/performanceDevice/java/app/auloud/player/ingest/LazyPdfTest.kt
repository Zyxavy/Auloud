package app.auloud.player.ingest

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.reader.audioPdfPage
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LazyPdfTest {

    @Test
    fun blankOpeningPages_emitsFirstNonemptyRangeBeforeLaterRanges(): Unit = runBlocking {
        val book = FakePdfBook(
            pages = pagesOf(
                count = 80,
                entries = mapOf(
                    1 to "   ",
                    20 to "\n\t\r\n",
                    25 to "  \n  ",
                    42 to "First real paragraph.\n\nSecond paragraph on page forty-two.",
                    59 to "Closing text in third range.",
                    65 to "Later chapter text."
                )
            ),
            title = "   ",
            author = "Ada"
        )

        val outcome = assertLazyMatchesEager(
            book = book,
            displayName = "BlankStart.PDF",
            expectedReadsBeforeFirst = listOf(1..20, 21..40, 41..60),
            expectedAllReads = listOf(1..20, 21..40, 41..60, 61..80)
        )

        assertEquals("BlankStart", outcome.lazy.title)
        assertEquals(2, outcome.lazy.structure.chapters.size)
        val first = outcome.first
        assertNotNull(first)
        assertEquals(1, first!!.index)
        assertEquals("Pages 41\u201360", first.title)
        assertEquals("pages-41-60", first.href)
        assertEquals(listOf(42, 42, 59), first.blocks.map { it.page })
        assertEquals(listOf(1, 2), outcome.lazy.structure.chapters.map { it.index })
    }

    @Test
    fun skippedMiddleAndPartialTrailingRange_preservesStableNumberingAndPageNavigation(): Unit = runBlocking {
        val book = FakePdfBook(
            pages = pagesOf(
                count = 65,
                entries = mapOf(
                    1 to "Opening page text.",
                    18 to "Late opening range text.",
                    25 to "   \n\t  ",
                    44 to "Text after skipped middle.",
                    63 to "Partial trailing range. \"Ready to jump,\" she said.",
                    65 to "Final page of partial range."
                )
            )
        )

        val outcome = assertLazyMatchesEager(
            book = book,
            displayName = "GappedTail.pdf",
            expectedReadsBeforeFirst = listOf(1..20),
            expectedAllReads = listOf(1..20, 21..40, 41..60, 61..65)
        )

        val chapters = outcome.lazy.structure.chapters
        assertEquals(listOf(1, 2, 3), chapters.map { it.index })
        assertEquals(
            listOf("Pages 1\u201320", "Pages 41\u201360", "Pages 61\u201365"),
            chapters.map { it.title }
        )
        assertEquals(
            listOf("pages-1-20", "pages-41-60", "pages-61-65"),
            chapters.map { it.href }
        )
        assertEquals(
            listOf(listOf(1, 18), listOf(44), listOf(63, 65)),
            chapters.map { chapter -> chapter.blocks.map { it.page } }
        )

        val chapterAfterGap = toChapterText(chapters[1], chapters.size)
        assertEquals(2, chapterAfterGap.chapter)
        assertEquals(44, audioPdfPage(chapterAfterGap, 0L, chapterAfterGap.sentencesInOrder().first().sid))

        val trailingChapter = toChapterText(chapters[2], chapters.size)
        assertEquals(3, trailingChapter.chapter)
        val trailingSentences = trailingChapter.sentencesInOrder()
        val page63Sid = trailingSentences.first { it.page == 63 }.sid
        val page65Sid = trailingSentences.first { it.page == 65 }.sid
        assertTrue(page65Sid > page63Sid)
        assertEquals(63, audioPdfPage(trailingChapter, 0L, page63Sid))
        assertEquals(65, audioPdfPage(trailingChapter, 0L, page65Sid))
        assertNull(trailingSentences.firstOrNull { it.page == 25 })
        assertEquals("Final page of partial range.", trailingSentences.first { it.sid == page65Sid }.text)
    }

    @Test
    fun allEmptyPdf_neverCallsOnFirstAndMatchesEager(): Unit = runBlocking {
        val zeroPages = FakePdfBook(pages = emptyList(), title = "Zero", author = null)
        val zeroOutcome = assertLazyMatchesEager(
            book = zeroPages,
            displayName = "Zero.pdf",
            expectedAllReads = emptyList()
        )
        assertNull(zeroOutcome.first)
        assertTrue(zeroOutcome.lazy.structure.chapters.isEmpty())

        val blankPages = FakePdfBook(
            pages = pagesOf(
                count = 25,
                entries = mapOf(1 to "", 12 to "   ", 25 to "\n\t\r\n")
            ),
            title = "Blank",
            author = null
        )
        val blankOutcome = assertLazyMatchesEager(
            book = blankPages,
            displayName = "Blank.pdf",
            expectedAllReads = listOf(1..20, 21..25)
        )
        assertNull(blankOutcome.first)
        assertTrue(blankOutcome.lazy.structure.chapters.isEmpty())
    }

    @Test
    fun cancelAfterFirstCallback_stopsBeforeNextRangeAndRetriesCleanly(): Unit = runBlocking {
        val book = FakePdfBook(
            pages = pagesOf(
                count = 45,
                entries = mapOf(
                    1 to "First chapter opening.",
                    25 to "Second chapter middle.",
                    43 to "Third chapter tail."
                )
            )
        )

        var firstBeforeCancel: IngestChapter? = null
        var caughtCancel = false
        val job = launch {
            try {
                lazyPdfBook(
                    book = book,
                    sha256Hex = SAMPLE_SHA,
                    displayName = "CancelRetry.pdf",
                    onFirst = { chapter ->
                        firstBeforeCancel = chapter
                        this@launch.cancel()
                    }
                )
                fail("expected cancellation after first callback")
            } catch (e: CancellationException) {
                caughtCancel = true
                throw e
            }
        }
        job.join()

        assertTrue(caughtCancel)
        assertTrue(job.isCancelled)
        assertEquals(listOf(1..20), book.reads)
        assertEquals(1, firstBeforeCancel?.index)

        val retry = assertLazyMatchesEager(
            book = book,
            displayName = "CancelRetry.pdf",
            expectedReadsBeforeFirst = listOf(1..20),
            expectedAllReads = listOf(1..20, 21..40, 41..45)
        )
        assertEquals(firstBeforeCancel, retry.first)
        assertEquals(listOf(1, 2, 3), retry.lazy.structure.chapters.map { it.index })
    }

    @Test
    fun failureAfterFirstCallback_propagatesAndRetriesCleanly(): Unit = runBlocking {
        var failOnce = true
        val book = FakePdfBook(
            pages = pagesOf(
                count = 45,
                entries = mapOf(
                    1 to "First chapter opening.",
                    25 to "Second chapter middle.",
                    43 to "Third chapter tail."
                )
            ),
            beforeRange = { first, last ->
                if (failOnce && first == 21) {
                    failOnce = false
                    throw IOException("read error on $first..$last")
                }
            }
        )

        var firstBeforeFailure: IngestChapter? = null
        var caught: IOException? = null
        try {
            lazyPdfBook(
                book = book,
                sha256Hex = SAMPLE_SHA,
                displayName = "FailRetry.pdf",
                onFirst = { chapter -> firstBeforeFailure = chapter }
            )
            fail("expected IOException on second range")
        } catch (e: IOException) {
            caught = e
        }

        assertNotNull(caught)
        assertEquals(listOf(1..20, 21..40), book.reads)
        assertEquals(1, firstBeforeFailure?.index)

        val retry = assertLazyMatchesEager(
            book = book,
            displayName = "FailRetry.pdf",
            expectedReadsBeforeFirst = listOf(1..20),
            expectedAllReads = listOf(1..20, 21..40, 41..45)
        )
        assertEquals(firstBeforeFailure, retry.first)
        assertEquals(listOf(1, 2, 3), retry.lazy.structure.chapters.map { it.index })
    }

    private data class AssertionOutcome(
        val first: IngestChapter?,
        val lazy: StructuredPdf
    )

    private suspend fun assertLazyMatchesEager(
        book: FakePdfBook,
        displayName: String,
        expectedReadsBeforeFirst: List<IntRange>? = null,
        expectedAllReads: List<IntRange>? = null
    ): AssertionOutcome {
        val eagerChapters = PdfStructure.chapters(book)
        book.reads.clear()
        val emitted = ArrayList<IngestChapter>()
        var readsAtFirst: List<IntRange>? = null

        val lazy = lazyPdfBook(
            book = book,
            sha256Hex = SAMPLE_SHA,
            displayName = displayName,
            onFirst = { chapter ->
                emitted.add(chapter)
                if (readsAtFirst == null) readsAtFirst = book.reads.toList()
            }
        )

        assertEquals(DeviceBookIds.idForSha256(SAMPLE_SHA), lazy.bookId)
        assertEquals(SAMPLE_SHA, lazy.sha256Hex)
        assertEquals(book.author, lazy.author)
        assertEquals(book.pageCount, lazy.pageCount)
        assertTrue(lazy.structure.drops.isEmpty())
        assertEquals(eagerChapters, lazy.structure.chapters)
        if (eagerChapters.isEmpty()) {
            assertTrue("expected no onFirst callback for empty PDF", emitted.isEmpty())
        } else {
            assertEquals("expected exactly one onFirst callback", 1, emitted.size)
            assertEquals(eagerChapters.first(), emitted.single())
            if (expectedReadsBeforeFirst != null) {
                assertEquals(expectedReadsBeforeFirst, readsAtFirst)
            }
        }
        if (expectedAllReads != null) {
            assertEquals(expectedAllReads, book.reads)
        }
        return AssertionOutcome(emitted.firstOrNull(), lazy)
    }

    private fun toChapterText(chapter: IngestChapter, totalChapters: Int): ChapterText {
        val warnings = ArrayList<String>()
        val split = SentenceSplitter.splitChapter(chapter, warnings)
        val dialogue = DialogueTagger.tagChapter(chapter, split, warnings)
        val path = IngestWriter.chapterRel(chapter.index, totalChapters)
        val json = IngestWriter.renderChapterJson(chapter, dialogue)
        return ChapterTextLoader.parse(path, json).getOrThrow()
    }

    private fun pagesOf(count: Int, entries: Map<Int, String>): List<String> =
        List(count) { index -> entries[index + 1] ?: "" }

    private class FakePdfBook(
        private val pages: List<String>,
        override val title: String? = "Sample PDF",
        override val author: String? = "Sample Author",
        private val beforeRange: (first: Int, last: Int) -> Unit = { _, _ -> }
    ) : PdfBook {
        override val pageCount: Int = pages.size
        val reads = ArrayList<IntRange>()

        override fun pageText(page: Int): String {
            require(page in 1..pageCount) { "page $page out of $pageCount" }
            return pages[page - 1]
        }

        override fun pagesText(first: Int, last: Int): List<String> {
            require(first in 1..last && last <= pageCount) { "pages $first..$last out of $pageCount" }
            reads.add(first..last)
            beforeRange(first, last)
            return super.pagesText(first, last)
        }

        override fun close() = Unit
    }

    private companion object {
        private const val SAMPLE_SHA =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
