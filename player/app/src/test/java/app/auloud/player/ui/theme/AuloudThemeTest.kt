package app.auloud.player.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RD1: scheme selection and the DESIGN.md palette, on plain JVM. */
class AuloudThemeTest {

    @Test
    fun system_followsTheSystemNightFlag() {
        assertTrue(useDarkTheme(ThemeMode.System, systemDark = true))
        assertFalse(useDarkTheme(ThemeMode.System, systemDark = false))
    }

    @Test
    fun explicitChoice_ignoresTheSystem() {
        assertFalse(useDarkTheme(ThemeMode.Light, systemDark = true))
        assertTrue(useDarkTheme(ThemeMode.Dark, systemDark = false))
    }

    @Test
    fun schemes_carryTheDesignMdKeyColors() {
        val light = auloudColorScheme(dark = false)
        val dark = auloudColorScheme(dark = true)
        assertEquals(Color(0xFF8E2F1C), light.primary)
        assertEquals(Color(0xFFF7F2EA), light.background)
        assertEquals(Color(0xFFFFB4A2), dark.primary)
        assertEquals(Color(0xFF16110E), dark.background)
    }

    @Test
    fun textPairs_meetWcagAa_inBothSchemes() {
        for (dark in listOf(false, true)) {
            val s = auloudColorScheme(dark)
            val pairs = mapOf(
                "onSurface/background" to (s.onSurface to s.background),
                "onSurfaceVariant/background" to (s.onSurfaceVariant to s.background),
                "primary/background" to (s.primary to s.background),
                "onPrimary/primary" to (s.onPrimary to s.primary),
                "onPrimaryContainer/primaryContainer" to (s.onPrimaryContainer to s.primaryContainer),
                "onSecondaryContainer/secondaryContainer" to (s.onSecondaryContainer to s.secondaryContainer),
                "onTertiaryContainer/tertiaryContainer" to (s.onTertiaryContainer to s.tertiaryContainer),
                "tertiary/background" to (s.tertiary to s.background),
                "error/background" to (s.error to s.background),
                "onError/error" to (s.onError to s.error)
            )
            for ((name, p) in pairs) {
                val ratio = contrast(p.first, p.second)
                assertTrue("dark=$dark $name $ratio", ratio >= 4.5)
            }
        }
    }

    @Test
    fun readerHighlight_keepsTextLegible_inBothSchemes() {
        for (dark in listOf(false, true)) {
            val s = auloudColorScheme(dark)
            val e = auloudExtraColors(dark)
            assertTrue(contrast(s.onSurface, e.highlight) >= 4.5)
            assertTrue(contrast(e.cue, e.highlight) >= 4.5)
        }
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }
}
