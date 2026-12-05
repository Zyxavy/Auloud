package app.auloud.player.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class BookStatusTest {

    @Test
    fun labels_matchDesignWords() {
        assertEquals("Ready", BookStatus.Ready.label)
        assertEquals("Partly made", BookStatus.PartlyMade.label)
        assertEquals("Live voice", BookStatus.LiveVoice.label)
        assertEquals("Not made yet", BookStatus.NotMade.label)
    }
}
