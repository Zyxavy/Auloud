package app.auloud.player.reader

import app.auloud.player.bundle.Block
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Sentence
import app.auloud.player.ingest.PdfStructure
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfChaptersTest {
    @Test fun footnotesCanPrecedeWrappedChapterHeadings() = runBlocking {
        val chapters = pdfChapters(1) {
            ChapterText("2.0", 1, "Pages", blocks = listOf(Block(1, "para", sentences = listOf(
                Sentence(1, "narrator", text = "1 See Chapter 2 for background.", page = 8),
                Sentence(2, "narrator", text = "Footnote. CHAPTER 3 Learning From Examples We begin.", page = 8)
            ))))
        }
        assertEquals(2, chapters.single().sid)
        val glyphs = listOf("CHAPTER 3", "Learning From", "Examples", "First paragraph.").flatMapIndexed { i, text ->
            val top = (i + 1) * .05f
            listOf(PdfGlyph(text, .1f, top, .9f, top + if (i == 3) .01f else .03f),
                PdfGlyph("\n", .9f, top, .9f, top))
        }
        assertEquals("Chapter 3 - Learning From Examples", printedChapterTitle("Chapter 3", glyphs))
    }

    @Test fun latePageChecksOnlyTheMatchingChunk() = runBlocking {
        val entries = (0..43).map { ChapterEntry(it, "Pages ${it * 20 + 1}\u2013${it * 20 + 20}", 0L) }
        val reads = mutableListOf<Int>()
        val target = pdfSpeechTarget(861, 0, null, entries.size, hint = pdfChapterHint(entries, 861)) { index ->
            reads.add(index)
            ChapterText("2.0", index + 1, "Last", blocks = listOf(Block(1, "para", sentences = listOf(
                Sentence(1, "narrator", text = "Last chapter.", page = 861)
            ))))
        }
        assertEquals(listOf(43), reads)
        assertEquals(43, target?.chapterIndex)
        assertNull(pdfChapterHint(entries, 0))
    }

    @Test
    fun newImportsKeepHeadingSeparateFromBody() {
        assertEquals(
            listOf("CHAPTER 4 Training Models", "We begin with a simple model."),
            PdfStructure.paragraphs("CHAPTER 4\nTraining Models\nWe begin with\na simple model.")
        )
        assertNull(PdfStructure.chapterHeading("Chapter 4 describes a simple model."))
        assertNull(PdfStructure.chapterHeading("Chapter 4 Training Models ........ 90"))
    }

    @Test
    fun flattenedHeadingsUseTheOriginalChunkAndSentence() = runBlocking {
        val reads = mutableListOf<Int>()
        val targets = pdfChapters(3) { index ->
            reads.add(index)
            val sentences = when (index) {
                0 -> listOf(
                    Sentence(1, "narrator", text = "Preface", page = 1),
                    Sentence(2, "narrator", text = "CHAPTER 3 Classification In Chapter 1 we saw", page = 8),
                    Sentence(3, "narrator", text = "CHAPTER 3 Classification", page = 9),
                    Sentence(4, "narrator", text = "CHAPTER 4 Training Models We begin", page = 17)
                )
                1 -> return@pdfChapters null
                else -> listOf(Sentence(1, "narrator", text = "Chapter V", page = 46))
            }
            ChapterText("2.0", index + 1, "Pages", blocks = listOf(Block(1, "para", sentences = sentences)))
        }
        assertEquals(listOf(0, 1, 2), reads)
        assertEquals(
            listOf(
                PdfChapter("Chapter 3 - Classification", 0, 8, 2),
                PdfChapter("Chapter 4 - Training Models", 0, 17, 4),
                PdfChapter("Chapter V", 2, 46, 1)
            ),
            targets
        )
    }
}
