package app.auloud.player.reader

import app.auloud.player.bundle.Block
import app.auloud.player.bundle.Sentence
import app.auloud.player.bundle.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RA4: paragraph layout on plain JVM — joining, spacing fallback, span
 * rebasing/clamping, and edge cases.
 */
class ParagraphLayoutTest {

    private fun sentence(sid: Int, text: String, spans: List<Span> = emptyList()): Sentence {
        return Sentence(sid, "narrator", 0, 100, text, spans)
    }

    @Test
    fun scribeStyle_concatenatesAsStored() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "First. "),
            sentence(2, "Second. ")
        ))
        val layout = layoutParagraph(block)
        assertEquals("First. Second. ", layout.text)
        assertEquals(
            listOf(SentenceRange(1, 0, 7), SentenceRange(2, 7, 15)),
            layout.sentences
        )
    }

    @Test
    fun trimmedSource_getsOneInsertedSpace() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "First."),
            sentence(2, "Second.")
        ))
        val layout = layoutParagraph(block)
        assertEquals("First. Second.", layout.text)
        assertEquals(SentenceRange(1, 0, 7), layout.sentences[0])
        assertEquals(SentenceRange(2, 7, 14), layout.sentences[1])
    }

    @Test
    fun splitPairLeadingSpace_noDoubleSpace() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "\"We should leave,\""),
            sentence(2, " Alice said.")
        ))
        val layout = layoutParagraph(block)
        assertEquals("\"We should leave,\" Alice said.", layout.text)
        assertEquals(SentenceRange(1, 0, 18), layout.sentences[0])
        assertEquals(SentenceRange(2, 18, 30), layout.sentences[1])
        assertEquals(layout.sentences[1].start, layout.sentences[0].end)
    }

    @Test
    fun italicSpan_rebasedOntoParagraph() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "Plain. "),
            sentence(2, "Some words here. ", listOf(Span(5, 10, "italic")))
        ))
        val layout = layoutParagraph(block)
        // Second sentence starts at 7; span covers "words" (7+5=12 .. 7+10=17).
        assertEquals(listOf(12 until 17), layout.italics)
        assertTrue(layout.bolds.isEmpty())
        assertEquals("words", layout.text.substring(12, 17))
    }

    @Test
    fun boldAndUnknownStyles() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "Bold and odd. ", listOf(Span(0, 4, "bold"), Span(9, 12, "underline")))
        ))
        val layout = layoutParagraph(block)
        assertEquals(listOf(0 until 4), layout.bolds)
        assertTrue(layout.italics.isEmpty())
    }

    @Test
    fun outOfRangeSpan_clampedToSentence() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "Short. ", listOf(Span(0, 99, "italic")))
        ))
        val layout = layoutParagraph(block)
        assertEquals(listOf(0 until 7), layout.italics)
    }

    @Test
    fun emptyBlock_yieldsEmptyLayout() {
        val layout = layoutParagraph(Block(1, "break"))
        assertEquals("", layout.text)
        assertTrue(layout.sentences.isEmpty())
        assertTrue(layout.italics.isEmpty())
    }

    @Test
    fun whitespaceOnlySentences_joinWithoutCrashing() {
        val block = Block(1, "para", sentences = listOf(
            sentence(1, "   "),
            sentence(2, "Words. ")
        ))
        val layout = layoutParagraph(block)
        assertEquals("   Words. ", layout.text)
        assertEquals(2, layout.sentences.size)
        assertEquals(SentenceRange(1, 0, 3), layout.sentences[0])
    }

    @Test
    fun highlightRange_changesOnlyForBlocksHoldingOldOrNewSid() {
        val a = layoutParagraph(Block(1, "para", sentences = listOf(sentence(1, "A. "), sentence(2, "B. "))))
        val b = layoutParagraph(Block(2, "para", sentences = listOf(sentence(3, "C. "), sentence(4, "D. "))))
        val c = layoutParagraph(Block(3, "para", sentences = listOf(sentence(5, "E. "))))
        val layouts = listOf(a, b, c)
        // 2 -> 3 crosses a block boundary: a and b change, c does not.
        val changed = layouts.map { highlightRangeFor(it.sentences, 2) != highlightRangeFor(it.sentences, 3) }
        assertEquals(listOf(true, true, false), changed)
        // 3 -> 4 stays inside b: only b changes.
        val same = layouts.map { highlightRangeFor(it.sentences, 3) != highlightRangeFor(it.sentences, 4) }
        assertEquals(listOf(false, true, false), same)
        assertEquals(null, highlightRangeFor(a.sentences, null))
        // The range follows the sid sequence a live voice produces.
        assertEquals(SentenceRange(1, 0, 3), highlightRangeFor(a.sentences, 1))
        assertEquals(SentenceRange(2, 3, 6), highlightRangeFor(a.sentences, 2))
    }
}
