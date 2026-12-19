package app.auloud.player.reader

import app.auloud.player.tts.StreamTextRange
import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenHighlightTest {
    @Test
    fun rebasesWordAndKeepsSentenceWhenTimingIsUnavailable() {
        val sentence = SentenceRange(4, 10, 24)
        fun highlight(word: StreamTextRange?) = resolveSpokenHighlight(sentence, word) { start, end ->
            sentence.copy(start = start, end = end)
        }
        assertEquals(SentenceRange(4, 12, 16), highlight(StreamTextRange(4, 2, 6)))
        assertEquals(sentence, highlight(null))
        assertEquals(sentence, highlight(StreamTextRange(3, 2, 6)))
        assertEquals(sentence, highlight(StreamTextRange(4, 2, 15)))
    }
}
