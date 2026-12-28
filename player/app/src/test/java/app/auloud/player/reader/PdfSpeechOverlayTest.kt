package app.auloud.player.reader

import androidx.compose.ui.geometry.Offset
import app.auloud.player.bundle.Block
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Sentence
import app.auloud.player.playback.PdfSpeaking
import app.auloud.player.tts.StreamTextRange
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfSpeechOverlayTest {

    private fun lineGlyphs(
        text: String,
        left: Float,
        top: Float,
        charWidth: Float = 0.015f,
        height: Float = 0.02f,
        trailingNewline: Boolean = true
    ): List<PdfGlyph> {
        val out = ArrayList<PdfGlyph>(text.length + 1)
        var x = left
        for (ch in text) {
            out.add(PdfGlyph(ch.toString(), x, top, x + charWidth, top + height))
            x += charWidth
        }
        if (trailingNewline) out.add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
        return out
    }

    private fun chapterWith(vararg blocks: Block): ChapterText = ChapterText(
        specVersion = "1.1",
        chapter = 1,
        title = "Chapter 1",
        durationMs = 4000L,
        blocks = blocks.toList()
    )

    @Test
    fun importedWrapAndLeadingSpaceKeepCallbackOffsetsAndSelectionInSync() {
        val map = PdfSelection(lineGlyphs("“Inter-", .1f, .1f) +
            lineGlyphs("national travel.” Go.", .1f, .2f))
        val text = "  \"Inter- national travel.\""
        val chapter = chapterWith(Block(id = 1, type = "para", sentences = listOf(
            Sentence(sid = 1, speaker = "narrator", text = text, page = 2),
            Sentence(sid = 2, speaker = "narrator", text = "Go.", page = 2)
        )))
        val speaking = requireNotNull(chapterPdfSpeaking(chapter, 1))
        val sentence = requireNotNull(resolvePdfSpeakingRange(speaking, map))
        assertEquals("“International travel.”", map.text.substring(sentence))
        val start = text.indexOf("travel")
        val word = StreamTextRange(1, start, start + 6)
        assertEquals("travel", map.text.substring(pdfWordRange(speaking, map, sentence, word)))
        assertEquals(sentence, pdfWordRange(speaking, map, sentence, word.copy(start = 0, end = 1)))
        val at = map.text.indexOf("Go.")
        assertEquals(speaking.text.indexOf("Go."), pdfTextOffset(map.text, map.text.indices, at, speaking.text))
    }

    @Test
    fun uniqueContextAlignsRepeatedChunksAcrossDifferentHeadings() {
        val source = "Chapter A. Stop. Turn around. Stop. Walk away."
        val target = "Page 23. Stop. Turn around. Stop. Walk away."
        val at = source.lastIndexOf("Stop.")
        val mapped = pdfTextMatch(source, at until at + 5, target)
        assertEquals(target.lastIndexOf("Stop."), mapped?.first)
        assertNull(pdfTextMatch("Stop.", 0..4, target))
        assertNull(pdfTextMatch("Turn right.", 0..10, target))
    }

    @Test
    fun selectedPointMustBeInsideTheVerifiedChapterFragment() {
        val page = "Running header. The ﬁrst chapter."
        val chunk = "The first chapter."
        assertEquals(chunk.indexOf("chapter"), pdfTextOffset(page, page.indices, page.indexOf("chapter"), chunk))
        assertNull(pdfTextOffset(page, page.indices, 0, chunk))
    }

    @Test
    fun streamWordTracksTheCorrectOccurrenceEvenWithAnOmittedHeader() {
        val map = PdfSelection(lineGlyphs("Chapter 3", .1f, .1f) +
            lineGlyphs("Go go home.", .1f, .2f) + lineGlyphs("Go go home.", .1f, .3f))
        val speech = PdfSpeaking(3, 2, "Go go home. Go go home.", 12..22)
        val sentence = requireNotNull(resolvePdfSpeakingRange(speech, map))
        assertEquals(map.text.lastIndexOf("Go go home."), sentence.first)
        val word = StreamTextRange(2, 3, 5)
        val mapped = pdfWordRange(speech, map, sentence, word)
        assertEquals("go", map.text.substring(mapped))
        assertEquals(map.text.lastIndexOf("go"), mapped.first)
        assertEquals(map.boxes(mapped), pdfSpeechHighlight(speech, 3, map, word)?.boxes)
        assertEquals(sentence, pdfWordRange(speech, map, sentence, word.copy(sid = 1)))
        assertEquals(sentence, pdfWordRange(speech, map, sentence, word.copy(end = 100)))
    }

    @Test
    fun selectionAndStreamingUseTheSameUniquePassageAcrossPageDifferences() = runBlocking {
        val map = PdfSelection(lineGlyphs("Page seven", .1f, .1f) +
            lineGlyphs("The boat sails.", .1f, .2f) + lineGlyphs("We wave.", .1f, .3f))
        val chapter = chapterWith(Block(id = 1, type = "para", sentences = listOf(
            Sentence(sid = 1, speaker = "narrator", text = "The boat sails.", page = 7),
            Sentence(sid = 2, speaker = "narrator", text = "We wave.", page = 7)
        )))
        val passage = PdfPassage(map, map.text.indexOf("wave"))
        val target = pdfSpeechTarget(7, 0, chapter, 1, passage) { error("already loaded") }
        assertEquals(2, target?.sid)
        val speaking = requireNotNull(chapterPdfSpeaking(chapter, 2))
        assertEquals("We wave.", map.text.substring(requireNotNull(resolvePdfSpeakingRange(speaking, map))))
        assertNull(pdfTextMatch("We wave.", 0..7, "We wave. We wave."))
    }

    @Test
    fun exactPreviewSpeakingMapsSentenceRangeAndRefusesWrongPageOrInvalidRanges() {
        val glyphs = buildList {
            addAll(lineGlyphs("First line here.", 0.10f, 0.10f))
            addAll(lineGlyphs("Second sentence wraps", 0.10f, 0.16f))
            addAll(lineGlyphs("onto another line.", 0.10f, 0.22f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        assertFalse(selection.uncertain)
        val secondRange = selection.sentenceRanges[1]
        assertEquals("Second sentence wraps onto another line.", selection.text.substring(secondRange))

        val speaking = PdfSpeaking(page = 7, sid = 2, text = selection.text, range = secondRange)
        val highlight = pdfSpeechHighlight(speaking, selectionPage = 7, selection = selection)
        assertNotNull(highlight)
        assertEquals(7, highlight!!.page)
        assertEquals(2, highlight.boxes.size)
        assertEquals("Second sentence wraps", highlight.boxes[0].text)
        assertEquals("onto another line.", highlight.boxes[1].text)

        // Exact page match required before drawing any highlight.
        assertNull(pdfSpeechHighlight(speaking, selectionPage = 8, selection = selection))
        assertNull(pdfSpeechHighlight(null, selectionPage = 7, selection = selection))
        assertNull(pdfSpeechHighlight(speaking, selectionPage = 7, selection = null))

        // Out-of-bounds, empty, and whitespace-only ranges are rejected.
        assertNull(resolvePdfSpeakingRange(speaking.copy(range = IntRange.EMPTY), selection))
        assertNull(resolvePdfSpeakingRange(speaking.copy(range = 0..selection.text.length), selection))
        val spaceAt = selection.text.indexOf(' ')
        assertNull(resolvePdfSpeakingRange(speaking.copy(range = spaceAt..spaceAt), selection))

        // Exact preview offsets identify a column even on an uncertain page.
        val columns = PdfSelection(buildList {
            addAll(lineGlyphs("Left column.", 0.05f, 0.10f))
            addAll(lineGlyphs("Right column.", 0.55f, 0.10f, trailingNewline = false))
        })
        assertTrue(columns.uncertain)
        val colRange = columns.sentenceRanges.first()
        assertEquals(columns.boxes(colRange), pdfSpeechHighlight(PdfSpeaking(7, 1, columns.text, colRange), 7, columns)?.boxes)
    }

    @Test
    fun mixedPageAlignsProseInBothDirectionsWithoutHighlightingMergedHeading() {
        val body = "The loop runs until the queue is empty."
        val map = PdfSelection(
            lineGlyphs("Fig. 2", .05f, .1f) + lineGlyphs("x = 42", .55f, .1f) +
                lineGlyphs(body, .05f, .3f) + lineGlyphs("Footnote", .05f, .5f)
        )
        assertTrue(map.uncertain)
        val text = "Chapter 3 $body"
        val speech = PdfSpeaking(7, 1, text, text.indices)
        val sentence = requireNotNull(resolvePdfSpeakingRange(speech, map))
        assertEquals(body, map.text.substring(sentence))
        val offset = map.text.indexOf("queue")
        assertEquals(text.indexOf("queue"), pdfTextOffset(map.text, map.text.indices, offset, text))
        assertNull(pdfTextOffset(map.text, map.text.indices, map.text.indexOf("Fig"), text))
        val start = text.indexOf("queue")
        val callback = StreamTextRange(1, start, start + 5)
        assertEquals(offset until offset + 5, pdfWordRange(speech, map, sentence, callback))
        assertEquals(sentence, pdfWordRange(speech, map, sentence, StreamTextRange(1, 0, 7)))
    }

    @Test
    fun localAlignmentRejectsRepeatedProseAndConflictingContextAroundATap() {
        val body = "The loop runs until the queue is empty."
        val map = PdfSelection(lineGlyphs(body, .1f, .1f) + lineGlyphs(body, .1f, .2f))
        val text = "Chapter 3 $body"
        assertNull(resolvePdfSpeakingRange(PdfSpeaking(7, 1, text, text.indices), map))
        assertNull(pdfTextOffset(map.text, map.text.indices, map.text.indexOf("queue"), text))
        val source = "One long introduction X followed by a conclusion."
        val target = "One long introduction X instead. Another X followed by a conclusion."
        assertNull(pdfTextOffset(source, source.indices, source.indexOf('X'), target))
        val code = "Now initialize the connectionPool."
        assertNull(pdfTextOffset(code, code.indices, code.indexOf("connection"), "Now initialize the connectionMap."))
    }

    @Test
    fun importedBookChapterSpeakingDisambiguatesRepeatsWithPageContext() {
        val glyphs = buildList {
            addAll(lineGlyphs("Repeat me.", 0.10f, 0.10f))
            add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
            addAll(lineGlyphs("Repeat me.", 0.10f, 0.25f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        assertEquals("Repeat me.\n\nRepeat me.", selection.text)

        val chapter = chapterWith(
            Block(
                id = 1,
                type = "para",
                sentences = listOf(
                    Sentence(sid = 1, speaker = "narrator", startMs = 0L, endMs = 500L, text = "Repeat me.", page = 3)
                )
            ),
            Block(
                id = 2,
                type = "para",
                sentences = listOf(
                    Sentence(sid = 2, speaker = "narrator", startMs = 500L, endMs = 1000L, text = " Repeat me.", page = 3)
                )
            ),
            Block(
                id = 3,
                type = "para",
                sentences = listOf(
                    Sentence(sid = 3, speaker = "narrator", startMs = 1000L, endMs = 1500L, text = "Next page.", page = 4)
                )
            )
        )

        // Inactive playback produces no audible speaking state.
        assertNull(chapterPdfSpeaking(chapter, sid = 2, playing = false))
        assertNull(chapterPdfSpeaking(chapter, sid = null, playing = true))
        assertNull(chapterPdfSpeaking(null, sid = 2, playing = true))

        // Active second repeated sentence resolves strictly to the second line on page 3.
        val active = chapterPdfSpeaking(chapter, sid = 2, playing = true)
        assertNotNull(active)
        assertEquals(3, active!!.page)
        assertEquals(2, active.sid)
        assertEquals("Repeat me.", active.text.substring(active.range))

        val highlight = pdfSpeechHighlight(active, selectionPage = 3, selection = selection)
        assertNotNull(highlight)
        assertEquals(1, highlight!!.boxes.size)
        assertEquals(0.25f, highlight.boxes[0].top, 0.0001f)

        // Partial or mismatched page text refuses to guess.
        val partialChapter = chapterWith(
            Block(
                id = 1,
                type = "para",
                sentences = listOf(
                    Sentence(sid = 1, speaker = "narrator", startMs = 0L, endMs = 500L, text = "Repeat me.", page = 3)
                )
            )
        )
        val partialSpeaking = chapterPdfSpeaking(partialChapter, sid = 1, playing = true)!!
        assertNull(pdfSpeechHighlight(partialSpeaking, selectionPage = 3, selection = selection))

        // Sentences without source PDF page numbers produce no sentence highlight (timed page fallback stays).
        val noPageChapter = chapterWith(
            Block(
                id = 1,
                type = "para",
                sentences = listOf(
                    Sentence(sid = 1, speaker = "narrator", startMs = 0L, endMs = 500L, text = "Repeat me.", page = null)
                )
            )
        )
        assertNull(chapterPdfSpeaking(noPageChapter, sid = 1, playing = true))
    }

    @Test
    fun selectionCacheAvoidsRepeatedExtractionAcrossSentencesAndHandlesFailuresAndCancel() = runBlocking {
        val cache = PdfSelectionCache(maxEntries = 2)
        val page1 = PdfSelection(lineGlyphs("Sentence one. Sentence two.", 0.1f, 0.1f, trailingNewline = false))
        val page2 = PdfSelection(lineGlyphs("Page two line.", 0.1f, 0.1f, trailingNewline = false))
        val page3 = PdfSelection(lineGlyphs("Page three line.", 0.1f, 0.1f, trailingNewline = false))

        var extractions = 0
        suspend fun load(page: Int, result: PdfSelection? = null, fail: Throwable? = null): PdfSelection? =
            loadPdfSelectionForSpeech(cache, page) {
                extractions++
                if (fail != null) throw fail
                result
            }

        // Advancing multiple sentences on page 1 extracts only once.
        assertSame(page1, load(1, page1))
        assertSame(page1, load(1, page1))
        assertSame(page1, load(1, page1))
        assertEquals(1, extractions)

        // Failed extraction is cached as null so subsequent sentences on that page do not hammer PDFBox.
        assertNull(load(2, fail = IOException("damaged page")))
        assertTrue(cache.contains(2))
        assertNull(load(2, result = page2))
        assertEquals(2, extractions)

        // Cancellation is rethrown and does NOT poison the cache.
        var cancelled = false
        try {
            load(3, fail = CancellationException("page jump"))
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertFalse(cache.contains(3))
        assertEquals(3, extractions)

        // Subsequent load of page 3 succeeds and evicts oldest entry (LRU bound = 2).
        assertSame(page3, load(3, page3))
        assertEquals(4, extractions)
        assertTrue(cache.contains(2))
        assertTrue(cache.contains(3))
        assertFalse(cache.contains(1))

        // Seeding from PdfPick overwrites and reuses without extraction.
        cache.put(2, page2)
        assertSame(page2, load(2))
        assertEquals(4, extractions)
    }

    @Test
    fun followBringsOffscreenLineIntoViewWithZoomCropAndHorizontalPan() {
        val paneWidth = 400
        val paneHeight = 600
        val height: (Int) -> Float = { paneWidth * 2.5f * 1.5f } // 1500f per page at 2.5x zoom
        val box = PdfGlyph("Spoken line.", left = 0.62f, top = 0.72f, right = 0.86f, bottom = 0.75f)
        val view = PdfViewport(page = 5, zoom = 2.5f, crop = 10, x = 0f, y = 0f, following = true)

        val next = followPdfSpeechViewport(
            view = view,
            targetPage = 5,
            boxes = listOf(box),
            paneWidth = paneWidth,
            paneHeight = paneHeight,
            count = 10,
            pageHeight = height
        )
        assertNotNull(next)
        assertEquals(5, next!!.page)
        assertTrue("expected horizontal pan right, got x=${next.x}", next.x > 0.5f)
        assertTrue("expected vertical scroll down, got y=${next.y}", next.y > 0.4f)

        // Verify the resulting screen coordinates via PdfFrame land squarely inside the pane.
        val h = height(5)
        val frame = PdfFrame(next, paneWidth, -next.y * h, h, 800, 1200)
        val topLeft = frame.screen(box.left, box.top)
        val bottomRight = frame.screen(box.right, box.bottom)
        assertTrue("left ${topLeft.x} must be >= 0", topLeft.x >= 0f)
        assertTrue("right ${bottomRight.x} must be <= $paneWidth", bottomRight.x <= paneWidth.toFloat())
        assertTrue("top ${topLeft.y} must be in upper half", topLeft.y in 0f..(paneHeight * 0.6f))
        assertTrue("bottom ${bottomRight.y} must be <= $paneHeight", bottomRight.y <= paneHeight.toFloat())

        // Calling again once settled is a no-op (no jitter or loop).
        assertNull(followPdfSpeechViewport(next, 5, listOf(box), paneWidth, paneHeight, 10, height))
    }

    @Test
    fun followSupportsContinuousScrollCrossPageAndHorizontalPagedClamp() {
        val paneWidth = 400
        val paneHeight = 600
        val heights = listOf(500f, 500f, 500f)
        val height: (Int) -> Float = { heights[it - 1] }

        // Continuous mode: page 2's top sentence is already comfortably visible while view.page == 1.
        val continuous = PdfViewport(page = 1, y = 0.5f, paged = false, following = true)
        val topOfPage2 = PdfGlyph("Top of page 2.", 0.1f, 0.05f, 0.7f, 0.09f)
        assertNull(
            followPdfSpeechViewport(continuous, 2, listOf(topOfPage2), paneWidth, paneHeight, 3, height)
        )

        // Continuous mode: sentence near bottom of page 2 scrolls page 2 into view.
        val bottomOfPage2 = PdfGlyph("Bottom of page 2.", 0.1f, 0.88f, 0.7f, 0.92f)
        val moved = followPdfSpeechViewport(continuous, 2, listOf(bottomOfPage2), paneWidth, paneHeight, 3, height)
        assertNotNull(moved)
        assertEquals(2, moved!!.page)

        // Horizontal paged mode: turns to page 2 even if continuous would have seen it, and clamps at bottom.
        val paged = PdfViewport(page = 1, zoom = 2f, paged = true, following = true)
        val pagedHeight: (Int) -> Float = { 1200f }
        val nearBottom = PdfGlyph("End of page.", 0.1f, 0.95f, 0.5f, 0.98f)
        val turned = followPdfSpeechViewport(paged, 2, listOf(nearBottom), paneWidth, paneHeight, 3, pagedHeight)
        assertNotNull(turned)
        assertEquals(2, turned!!.page)
        assertEquals(0.5f, turned.y, 0.001f)
        assertNull(followPdfSpeechViewport(turned, 2, listOf(nearBottom), paneWidth, paneHeight, 3, pagedHeight))
    }

    @Test
    fun browsingSuppressesFollowAndExtractionWhileBackToNowAndTimedFallbackWork() {
        val paneWidth = 400
        val paneHeight = 600
        val height: (Int) -> Float = { 800f }
        val box = PdfGlyph("Spoken.", 0.1f, 0.8f, 0.5f, 0.84f)

        // Browsing (following = false) suppresses viewport follow completely.
        val browsing = PdfViewport(page = 1, y = 0f, following = false)
        assertNull(followPdfSpeechViewport(browsing, 9, listOf(box), paneWidth, paneHeight, 10, height))

        // Off-screen extraction is suppressed while browsing away, enabled while following or on visible page.
        val speaking = PdfSpeaking(page = 9, sid = 1, text = "Spoken.", range = 0..6)
        assertNull(pdfSpeechExtractionPage(speaking, count = 10, following = false, visiblePages = listOf(1, 2)))
        assertEquals(9, pdfSpeechExtractionPage(speaking, count = 10, following = false, visiblePages = listOf(9)))
        assertEquals(9, pdfSpeechExtractionPage(speaking, count = 10, following = true, visiblePages = listOf(1)))
        assertNull(pdfSpeechExtractionPage(speaking, count = 5, following = true, visiblePages = listOf(1)))
        assertNull(pdfSpeechExtractionPage(null, count = 10, following = true, visiblePages = listOf(1)))

        // Back to now shows when browsing with any audio target (speech or timed fallback), hidden during selection.
        assertTrue(shouldShowPdfBackToNow(following = false, targetAudioPage = 9, hasSelection = false))
        assertFalse(shouldShowPdfBackToNow(following = true, targetAudioPage = 9, hasSelection = false))
        assertFalse(shouldShowPdfBackToNow(following = false, targetAudioPage = null, hasSelection = false))
        assertFalse(shouldShowPdfBackToNow(following = false, targetAudioPage = 9, hasSelection = true))

        // Resuming follow ("Back to now") jumps straight to the target page and line.
        val resumed = followPdfSpeechViewport(
            browsing.copy(following = true), 9, listOf(box), paneWidth, paneHeight, 10, height
        )
        assertNotNull(resumed)
        assertEquals(9, resumed!!.page)
        assertTrue(resumed.y > 0f)

        // Timed page fallback (empty boxes): follows page changes and stays put once on the timed page.
        val fallback = followPdfSpeechViewport(
            PdfViewport(page = 1, zoom = 2f, following = true), 4, emptyList(), paneWidth, paneHeight, 10, height
        )
        assertEquals(PdfViewport(page = 4, zoom = 2f, y = 0f, following = true), fallback)
        assertNull(followPdfSpeechViewport(fallback!!, 4, emptyList(), paneWidth, paneHeight, 10, height))

        // Before pane layout completes, still turns to the target page.
        assertEquals(
            PdfViewport(page = 4, following = true),
            followPdfSpeechViewport(PdfViewport(page = 1, following = true), 4, listOf(box), 0, 0, 10, height)
        )
    }

    @Test
    fun frameTransformMatchesHighlightBoxesUnderZoomCropAndScroll() {
        val selection = PdfSelection(lineGlyphs("Visible speech line.", 0.15f, 0.40f, trailingNewline = false))
        val range = selection.sentenceRanges.single()
        val highlight = pdfSpeechHighlight(PdfSpeaking(2, 1, selection.text, range), 2, selection)!!
        val box = highlight.boxes.single()

        val view = PdfViewport(page = 2, zoom = 2f, crop = 10, x = 0.25f, y = 0.25f)
        val frame = PdfFrame(view, paneWidth = 400, top = -view.y * 1200f, height = 1200f, bitmapWidth = 800, bitmapHeight = 1200)
        val topLeft = frame.screen(box.left, box.top)
        val bottomRight = frame.screen(box.right, box.bottom)
        assertTrue(bottomRight.x > topLeft.x)
        assertTrue(bottomRight.y > topLeft.y)
        val roundTrip = frame.page(Offset((topLeft.x + bottomRight.x) / 2f, (topLeft.y + bottomRight.y) / 2f))
        assertNotNull(roundTrip)
        assertTrue(roundTrip!!.x in box.left..box.right)
        assertTrue(roundTrip.y in box.top..box.bottom)
    }
}
