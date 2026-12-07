package app.auloud.player.reader

import app.auloud.player.tts.StreamTextRange
import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenHighlightTest {
    @Test
    fun rebasesWordAndKeepsSentenceWhenTimingIsUnavailable() {
        val sentence = SentenceRange(4, 10, 24)
        assertEquals(SentenceRange(4, 12, 16), spokenHighlight(sentence, StreamTextRange(4, 2, 6)))
        assertEquals(sentence, spokenHighlight(sentence, null))
        assertEquals(sentence, spokenHighlight(sentence, StreamTextRange(3, 2, 6)))
        assertEquals(sentence, spokenHighlight(sentence, StreamTextRange(4, 2, 15)))
    }
}
