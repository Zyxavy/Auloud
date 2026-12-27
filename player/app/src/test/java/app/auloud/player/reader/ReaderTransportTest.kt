package app.auloud.player.reader

import app.auloud.player.playback.PdfSpeaking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderTransportTest {
    @Test fun previewStepsStayOnTheCurrentPage() {
        val speaking = PdfSpeaking(4, 1, "First.\nNext.  \n", 0..5)
        assertTrue(speaking.hasNextSentence())
        assertFalse(speaking.copy(sid = 2, range = 7..11).hasNextSentence())
        assertFalse(speaking.copy(text = "First.").hasNextSentence())
    }
}
