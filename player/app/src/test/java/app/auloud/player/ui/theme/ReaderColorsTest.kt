package app.auloud.player.ui.theme

import androidx.compose.ui.graphics.Color
import app.auloud.player.reader.ReaderLineSpacing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ReaderColorsTest {
    @Test
    fun sepia_winsOverDark() {
        listOf(false, true).forEach { dark ->
            val c = readerColors(dark = dark, sepia = true)
            assertEquals(Color(0xFFF1E4CC), c.background)
            assertEquals(Color(0xFF3B2E22), c.onSurface)
            assertEquals(Color(0xFF6A5642), c.onSurfaceVariant)
            assertEquals(Color(0xFFE3C48C), c.highlight)
            assertEquals(Color(0xFF86301E), c.cue)
        }
    }

    @Test
    fun lightAndDark_useAppScheme() {
        val light = readerColors(dark = false, sepia = false)
        val dark = readerColors(dark = true, sepia = false)
        assertEquals(auloudColorScheme(false).background, light.background)
        assertEquals(auloudExtraColors(true).highlight, dark.highlight)
        assertNotEquals(light.background, dark.background)
    }

    @Test
    fun lineSpacing_multipliers() {
        assertEquals(1.4f, ReaderLineSpacing.Compact.multiplier, 0f)
        assertEquals(1.6f, ReaderLineSpacing.Normal.multiplier, 0f)
        assertEquals(1.8f, ReaderLineSpacing.Relaxed.multiplier, 0f)
    }
}
