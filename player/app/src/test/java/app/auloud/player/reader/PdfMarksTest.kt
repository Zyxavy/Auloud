package app.auloud.player.reader

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import app.auloud.player.storage.FakeSharedPreferences
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfMarksTest {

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

    @Test
    fun anchorCreatesAndRevalidatesNormalizedBoxesAcrossMultiLineAndRepeatedPhrases() {
        val glyphs = buildList {
            addAll(lineGlyphs("Harbor light fades.", 0.10f, 0.10f))
            addAll(lineGlyphs("Harbor light", 0.10f, 0.20f))
            addAll(lineGlyphs("fades again.", 0.10f, 0.25f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        val secondOccurrenceStart = selection.text.indexOf("Harbor light", startIndex = 5)
        val range = secondOccurrenceStart until (secondOccurrenceStart + "Harbor light fades".length)

        val anchor = createPdfHighlightAnchor(selection, range)
        assertNotNull(anchor)
        assertEquals("Harbor light fades", anchor!!.quote)
        assertEquals(pdfMarkSha256("Harbor light fades"), anchor.quoteHash)
        assertEquals(pdfMarkSha256(selection.text), anchor.pageHash)
        assertTrue(anchor.contextBefore.contains("fades."))
        assertTrue(anchor.contextAfter.contains("again."))

        val mark = checkNotNull(newPdfHighlight(page = 12, anchor = anchor, color = PdfMarkColor.GREEN, note = "Key image"))
        val boxes = revalidatePdfHighlight(mark, selection)
        assertNotNull(boxes)
        assertEquals(2, boxes!!.size)
        assertEquals(0.20f, boxes[0].top, 0.0001f)
        assertEquals(0.25f, boxes[1].top, 0.0001f)
        for (box in boxes) {
            assertTrue(box.left in 0f..1f && box.right in 0f..1f && box.right > box.left)
            assertTrue(box.top in 0f..1f && box.bottom in 0f..1f && box.bottom > box.top)
        }

        // Normalized coordinates survive zoom, crop, and viewport frame round-trips.
        val view = PdfViewport(page = 12, zoom = 2.5f, crop = 10, x = 0.2f, y = 0.1f)
        val frame = PdfFrame(view, paneWidth = 400, top = -view.y * 1200f, height = 1200f, bitmapWidth = 800, bitmapHeight = 1200)
        val topLeft = frame.screen(boxes[0].left, boxes[0].top)
        val bottomRight = frame.screen(boxes[0].right, boxes[0].bottom)
        val center = Offset((topLeft.x + bottomRight.x) / 2f, (topLeft.y + bottomRight.y) / 2f)
        val roundTrip = frame.page(center)
        assertNotNull(roundTrip)
        assertTrue(roundTrip!!.x in boxes[0].left..boxes[0].right)
        assertTrue(roundTrip.y in boxes[0].top..boxes[0].bottom)
    }

    @Test
    fun anchorTrimsSurroundingSpacesAndRejectsInvalidOrBlankSelections() {
        val selection = PdfSelection(lineGlyphs("Alpha beta gamma.", 0.10f, 0.10f, trailingNewline = false))
        val paddedRange = selection.text.indexOf(" beta ")..selection.text.indexOf(" gamma")
        val anchor = createPdfHighlightAnchor(selection, paddedRange)
        assertNotNull(anchor)
        assertEquals("beta", anchor!!.quote)

        // Blank, empty, or out-of-bounds ranges return null without guessing.
        val spaceAt = selection.text.indexOf(' ')
        assertNull(createPdfHighlightAnchor(selection, spaceAt..spaceAt))
        assertNull(createPdfHighlightAnchor(selection, IntRange.EMPTY))
        assertNull(createPdfHighlightAnchor(selection, -1..3))
        assertNull(createPdfHighlightAnchor(selection, 0..selection.text.length))
        assertNull(createPdfHighlightAnchor(PdfSelection(emptyList()), 0..0))
    }

    @Test
    fun changedPageDigestMarksHighlightUnresolvedWithNoSilentGuess() {
        val original = PdfSelection(lineGlyphs("The river bends north at dawn.", 0.10f, 0.10f, trailingNewline = false))
        val start = original.text.indexOf("river bends")
        val end = start + "river bends".length - 1
        val anchor = checkNotNull(createPdfHighlightAnchor(original, start..end))
        val mark = checkNotNull(newPdfHighlight(page = 4, anchor = anchor, color = PdfMarkColor.BLUE, note = "Check map"))

        // Even when the quote still appears at the same offsets, a changed page digest refuses to guess.
        val editedElsewhere = PdfSelection(lineGlyphs("The river bends south at dusk.", 0.10f, 0.10f, trailingNewline = false))
        assertNull(revalidatePdfHighlight(mark, editedElsewhere))

        // Moved quote on a shifted page also refuses to guess.
        val shifted = PdfSelection(lineGlyphs("Intro. The river bends north at dawn.", 0.10f, 0.10f, trailingNewline = false))
        assertNull(revalidatePdfHighlight(mark, shifted))

        // Blank/scanned replacement page returns null and resolves as UNRESOLVED.
        val cache = PdfMarkPageCache(maxEntries = 2)
        cache.putSelection(4, editedElsewhere)
        val paints = resolvePdfMarkPaints(listOf(4), listOf(mark), cache)
        assertTrue(paints.isEmpty())
        assertEquals(
            mapOf(mark.id to PdfMarkResolution.UNRESOLVED),
            evaluatePageResolutions(4, listOf(mark), cache)
        )
    }

    @Test
    fun localStorePersistsRoundTripEditsRemovalsAndIgnoresCorruptPayloads() {
        val prefs = FakeSharedPreferences()
        val store = PdfMarksStore(prefs)
        val sourceId = "book:book-1:${"a".repeat(64)}"

        val selection = PdfSelection(lineGlyphs("First chapter opening line.", 0.10f, 0.10f, trailingNewline = false))
        val anchor = checkNotNull(createPdfHighlightAnchor(selection, 0..12))
        val highlight = checkNotNull(
            newPdfHighlight(page = 7, anchor = anchor, color = PdfMarkColor.PINK, note = "  Important theme  ", now = 100L, id = "h1")
        )
        val bookmark = checkNotNull(newPdfBookmark(page = 2, note = "Start of section", now = 50L, id = "b1"))

        store.save(sourceId, listOf(highlight, bookmark))
        val loaded = store.load(sourceId)
        assertEquals(2, loaded.size)
        // Sorted by page ascending.
        assertEquals("b1", loaded[0].id)
        assertEquals(PdfMarkKind.BOOKMARK, loaded[0].kind)
        assertEquals("Start of section", loaded[0].note)
        assertEquals("h1", loaded[1].id)
        assertEquals(PdfMarkKind.HIGHLIGHT, loaded[1].kind)
        assertEquals(PdfMarkColor.PINK, loaded[1].color)
        assertEquals("Important theme", loaded[1].note)
        assertEquals(anchor, loaded[1].anchor)

        // Edit color and note and verify persistence.
        val edited = loaded[1].copy(color = PdfMarkColor.GREEN, note = "Revised note", updatedAt = 200L)
        store.save(sourceId, listOf(loaded[0], edited))
        val afterEdit = store.load(sourceId)
        assertEquals(PdfMarkColor.GREEN, afterEdit[1].color)
        assertEquals("Revised note", afterEdit[1].note)

        // Removing all marks clears the storage key cleanly.
        store.save(sourceId, emptyList())
        assertTrue(store.load(sourceId).isEmpty())
        assertFalse(prefs.contains(pdfMarksStorageKey(sourceId)))

        // Null or blank sourceId never crashes or writes.
        store.save(null, listOf(bookmark))
        store.save("   ", listOf(bookmark))
        assertTrue(store.load(null).isEmpty())

        // Corrupt JSON or wrong version decodes safely to empty; single bad entry is skipped.
        assertTrue(decodePdfMarks("not json").isEmpty())
        assertTrue(decodePdfMarks("""{"v":99,"marks":[]}""").isEmpty())
        val partial = """
            {
              "v": 1,
              "marks": [
                {"id": "bad", "page": 0, "kind": "bookmark"},
                {"id": "bad-hl", "page": 2, "kind": "highlight", "rangeStart": 0, "rangeEnd": 3, "quoteHash": "short", "pageHash": "short"},
                {"id": "ok", "page": 5, "kind": "bookmark", "color": "unknown-future", "note": "Keep me", "createdAt": 10, "updatedAt": 10}
              ]
            }
        """.trimIndent()
        val decoded = decodePdfMarks(partial)
        assertEquals(1, decoded.size)
        assertEquals("ok", decoded[0].id)
        assertEquals(5, decoded[0].page)
        assertEquals(PdfMarkColor.YELLOW, decoded[0].color)
        assertEquals("Keep me", decoded[0].note)
    }

    @Test
    fun restrictedPdfStopsExtractionAndNeverGuessesOrBuildsIndex() = runBlocking {
        val selection = PdfSelection(lineGlyphs("Restricted page content.", 0.10f, 0.10f, trailingNewline = false))
        val anchor = checkNotNull(createPdfHighlightAnchor(selection, 0..9))
        val markPage1 = checkNotNull(newPdfHighlight(page = 1, anchor = anchor, id = "m1"))
        val markPage2 = checkNotNull(newPdfHighlight(page = 2, anchor = anchor, id = "m2"))
        val bookmarkPage3 = checkNotNull(newPdfBookmark(page = 3, note = "Bookmark works without text", id = "b3"))
        val allMarks = listOf(markPage1, markPage2, bookmarkPage3)

        val cache = PdfMarkPageCache(maxEntries = 4)
        var calls = 0
        val first = loadPdfMarkPage(cache, 1) {
            calls++
            throw SecurityException("copying restricted")
        }
        assertNull(first)
        assertTrue(cache.restricted)
        assertEquals(1, calls)

        // Subsequent pages are never extracted once restricted is detected.
        assertTrue(pagesNeedingMarkExtraction(listOf(1, 2, 3), allMarks, cache).isEmpty())
        assertNull(loadPdfMarkPage(cache, 2) {
            calls++
            selection
        })
        assertEquals(1, calls)
        assertTrue(resolvePdfMarkPaints(listOf(1, 2, 3), allMarks, cache).isEmpty())
        assertEquals(
            mapOf("m1" to PdfMarkResolution.RESTRICTED),
            evaluatePageResolutions(1, allMarks, cache)
        )
    }

    @Test
    fun extractionIsBoundedToVisibleHighlightPagesHandlesFailuresCancellationAndEviction() = runBlocking {
        val page1 = PdfSelection(lineGlyphs("Page one text.", 0.10f, 0.10f, trailingNewline = false))
        val page5 = PdfSelection(lineGlyphs("Page five text.", 0.10f, 0.10f, trailingNewline = false))
        val page9 = PdfSelection(lineGlyphs("Page nine text.", 0.10f, 0.10f, trailingNewline = false))
        val hl1 = checkNotNull(newPdfHighlight(1, checkNotNull(createPdfHighlightAnchor(page1, 0..7)), PdfMarkColor.YELLOW, id = "h1"))
        val hl5 = checkNotNull(newPdfHighlight(5, checkNotNull(createPdfHighlightAnchor(page5, 0..8)), PdfMarkColor.BLUE, id = "h5"))
        val hl9 = checkNotNull(newPdfHighlight(9, checkNotNull(createPdfHighlightAnchor(page9, 0..8)), PdfMarkColor.GREEN, id = "h9"))
        val bm2 = checkNotNull(newPdfBookmark(2, id = "b2"))
        val marks = listOf(hl1, bm2, hl5, hl9)

        val cache = PdfMarkPageCache(maxEntries = 2)

        // Bookmarks and pages without highlights never trigger text extraction.
        assertEquals(emptyList<Int>(), pagesNeedingMarkExtraction(listOf(2, 3, 4), marks, cache))
        // Visible list is capped and filtered to highlight pages only.
        assertEquals(listOf(1, 5), pagesNeedingMarkExtraction(listOf(1, 2, 3, 5, 9), marks, cache))

        var extractions = 0
        assertNotNull(loadPdfMarkPage(cache, 1) {
            extractions++
            page1
        })
        // Cached hit does not re-extract.
        assertNotNull(loadPdfMarkPage(cache, 1) {
            extractions++
            page1
        })
        assertEquals(1, extractions)
        val paints1 = resolvePdfMarkPaints(listOf(1, 2), marks, cache)
        assertEquals(setOf(1), paints1.keys)
        assertEquals(PdfMarkColor.YELLOW.paintColor, paints1.getValue(1).single().color)

        // Transient IO error is cached as Unavailable so the UI does not spin.
        val failed = loadPdfMarkPage(cache, 5) {
            extractions++
            throw IOException("damaged stream")
        }
        assertEquals(PdfMarkPageEntry.Unavailable, failed)
        assertTrue(cache.contains(5))
        assertEquals(PdfMarkPageEntry.Unavailable, loadPdfMarkPage(cache, 5) {
            extractions++
            page5
        })
        assertEquals(2, extractions)
        assertEquals(mapOf("h5" to PdfMarkResolution.UNAVAILABLE), evaluatePageResolutions(5, marks, cache))

        // Cancellation is rethrown and does NOT poison the cache.
        var cancelled = false
        try {
            loadPdfMarkPage(cache, 9) {
                extractions++
                throw CancellationException("scrolled away")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertFalse(cache.contains(9))

        // Loading page 9 succeeds and evicts oldest entry (page 1) under LRU bound = 2.
        assertNotNull(loadPdfMarkPage(cache, 9) {
            extractions++
            page9
        })
        assertFalse(cache.contains(1))
        assertTrue(cache.contains(5))
        assertTrue(cache.contains(9))
        assertEquals(listOf(1), pagesNeedingMarkExtraction(listOf(1), marks, cache))
    }

    @Test
    fun migrationIntoFullBookKeepsBothSetsAfterEditing() {
        val store = PdfMarksStore(FakeSharedPreferences())
        val saved = (1..MAX_PDF_MARKS_PER_BOOK).map {
            checkNotNull(newPdfBookmark(page = it, note = "", now = 1L, id = "saved-$it"))
        }
        store.save("book", saved)
        store.save("preview", listOf(saved.last().copy(id = "new", page = saved.size + 1)))
        assertTrue(store.migrate("preview", "book"))
        val merged = store.load("book")
        assertEquals(saved.size + 1, merged.size)
        store.save("book", merged.map { if (it.id == "new") it.copy(note = "Edited") else it })
        assertEquals("Edited", store.load("book").last().note)
    }

    @Test
    fun migratePdfMarksMovesMergesDeduplicatesAndPreservesUnresolvedMarks() {
        val prefs = FakeSharedPreferences()
        val store = PdfMarksStore(prefs)
        val fromId = "preview:session-1"
        val toId = "book:device-1:${"b".repeat(64)}"

        val selection = PdfSelection(lineGlyphs("Migrated highlight text.", 0.10f, 0.10f, trailingNewline = false))
        val anchor = checkNotNull(createPdfHighlightAnchor(selection, 0..17))
        val previewHighlight = checkNotNull(
            newPdfHighlight(page = 3, anchor = anchor, color = PdfMarkColor.BLUE, note = "Preview note", now = 100L, id = "m-preview")
        )
        val unresolvedAnchor = anchor.copy(pageHash = "f".repeat(64))
        val unresolvedMark = checkNotNull(
            newPdfHighlight(page = 8, anchor = unresolvedAnchor, color = PdfMarkColor.PINK, note = "Keep unresolved", now = 120L, id = "m-unresolved")
        )
        val existingBookBookmark = checkNotNull(
            newPdfBookmark(page = 1, note = "Existing book mark", now = 50L, id = "m-book")
        )
        val duplicateContentInPreview = checkNotNull(
            newPdfBookmark(page = 1, note = "Existing book mark", now = 80L, id = "m-dup-id")
        )

        store.save(toId, listOf(existingBookBookmark))
        store.save(fromId, listOf(previewHighlight, unresolvedMark, duplicateContentInPreview))

        assertTrue(store.migrate(fromId, toId))
        // Source preview marks are cleared after atomic move.
        assertTrue(store.load(fromId).isEmpty())

        // Destination merges both sets, keeps unresolved marks, and deduplicates identical content.
        val migrated = store.load(toId)
        assertEquals(3, migrated.size)
        assertEquals(listOf("m-book", "m-preview", "m-unresolved"), migrated.map { it.id })

        // Repeated migration is a safe no-op and preserves destination marks.
        assertFalse(store.migrate(fromId, toId))
        assertEquals(migrated, store.load(toId))

        // Same-id or blank-id migration is rejected cleanly without losing data.
        assertFalse(store.migrate(toId, toId))
        assertFalse(store.migrate("", toId))
        assertFalse(store.migrate(fromId, ""))
        assertEquals(3, store.load(toId).size)
    }

    @Test
    fun migratePdfMarksTopLevelUsesContextPrefsAndResolvesIdConflictsByUpdatedAt() {
        val prefs = FakeSharedPreferences()
        val appContext = mockk<Context>()
        val callerContext = mockk<Context>()
        every { callerContext.applicationContext } returns appContext
        every { appContext.getSharedPreferences(PDF_MARKS_PREFS, Context.MODE_PRIVATE) } returns prefs

        val store = PdfMarksStore(prefs)
        val fromId = "preview:handoff-2"
        val toId = "book:device-2:${"c".repeat(64)}"

        val older = checkNotNull(newPdfBookmark(page = 5, note = "Older note", now = 100L, id = "shared-id"))
        val newer = older.copy(note = "Newer note", updatedAt = 250L)
        val tieExisting = checkNotNull(newPdfBookmark(page = 6, note = "Keep existing on tie", now = 300L, id = "tie-id"))
        val tieIncoming = tieExisting.copy(note = "Incoming tie ignored")

        store.save(toId, listOf(older, tieExisting))
        store.save(fromId, listOf(newer, tieIncoming))

        migratePdfMarks(callerContext, fromId, toId)

        assertTrue(store.load(fromId).isEmpty())
        val result = store.load(toId)
        assertEquals(2, result.size)
        assertEquals("Newer note", result[0].note)
        assertEquals("Keep existing on tie", result[1].note)
    }

    @Test
    fun highlightColorsStayDistinctFromSpeechHighlightAndSelectionOverlay() {
        val speechDay = Color(0x5CE6A832)
        val speechNight = Color(0x59F0B35A)
        val selectionBlue = Color(0x663889ff)
        val seenPaint = HashSet<Color>()
        val seenLabels = HashSet<String>()
        for (color in PdfMarkColor.entries) {
            assertTrue("duplicate paint color for ${color.name}", seenPaint.add(color.paintColor))
            assertTrue("duplicate label for ${color.name}", seenLabels.add(color.label))
            assertTrue(color.paintColor.alpha in 0.25f..0.45f)
            assertFalse(color.paintColor == speechDay)
            assertFalse(color.paintColor == speechNight)
            assertFalse(color.paintColor == selectionBlue)
        }
    }
}
