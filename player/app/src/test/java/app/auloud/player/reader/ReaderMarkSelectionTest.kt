package app.auloud.player.reader

import app.auloud.player.bundle.Block
import app.auloud.player.bundle.Sentence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderMarkSelectionTest {
    private val first = Sentence(sid = 1, speaker = "narrator", text = "An old oak.")
    private val second = Sentence(sid = 2, speaker = "narrator", text = "A silver moon.")
    private val sentences = listOf(first, second)

    @Test
    fun reverseSelectionKeepsItsWordsAcrossParagraphs() {
        val mark = checkNotNull(createReaderMark("book", 0, sentences, MarkPoint(2, 2, 8), MarkPoint(1, 3, 6), true))
        assertEquals("old oak. A silver", mark.preview)
        val firstLayout = layoutParagraph(Block(id = 1, type = "para", sentences = listOf(first)))
        val secondLayout = layoutParagraph(Block(id = 2, type = "para", sentences = listOf(second)))
        assertEquals(3 until first.text.length, markRangeInParagraph(mark, firstLayout))
        assertEquals(0 until 8, markRangeInParagraph(mark, secondLayout))
    }

    @Test
    fun unchangedTextRetainsMarkAndReplacementsBecomeUnresolved() {
        val point = MarkPoint(1, 3, 6)
        val mark = checkNotNull(createReaderMark("book", 0, sentences, point, point, false))
        assertTrue(mark.matchesText(sentences))
        assertFalse(mark.matchesText(listOf(first.copy(text = "An ash oak."), second)))
        assertFalse(mark.matchesText(listOf(second)))
        val invalid = MarkPoint(1, 20, 22)
        assertNull(createReaderMark("book", 0, sentences, invalid, invalid, true))
    }
}
