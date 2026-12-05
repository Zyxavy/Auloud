package app.auloud.player.library

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatWordCountTest {
    @Test fun formatsThousandsWithCommas() {
        assertEquals("0", formatWordCount(0))
        assertEquals("999", formatWordCount(999))
        assertEquals("1,234", formatWordCount(1234))
        assertEquals("1,234,567", formatWordCount(1234567))
    }
}
