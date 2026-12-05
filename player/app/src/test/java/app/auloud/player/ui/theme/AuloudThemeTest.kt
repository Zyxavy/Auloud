package app.auloud.player.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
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

    @Test
    fun containerText_meetsAa_inBothSchemes() {
        for (dark in listOf(false, true)) {
            val s = auloudColorScheme(dark)
            for (bg in listOf(s.surface, s.surfaceContainer, s.surfaceContainerHigh)) {
                assertTrue("dark=$dark onSurface $bg", contrast(s.onSurface, bg) >= 4.5)
                assertTrue("dark=$dark onSurfaceVariant $bg", contrast(s.onSurfaceVariant, bg) >= 4.5)
            }
        }
    }

    @Test
    fun readerTextPairs_meetAa_inLightDarkAndSepia() {
        val modes = mapOf("light" to (false to false), "dark" to (true to false), "sepia" to (false to true))
        for ((name, m) in modes) {
            val c = readerColors(dark = m.first, sepia = m.second)
            val pairs = mapOf(
                "onSurface/background" to (c.onSurface to c.background),
                "onSurfaceVariant/background" to (c.onSurfaceVariant to c.background),
                "cue/background" to (c.cue to c.background),
                "onSurface/highlight" to (c.onSurface to c.highlight),
                "cue/highlight" to (c.cue to c.highlight),
                "dialogue/background" to (c.dialogue to c.background),
                "dialogue/highlight" to (c.dialogue to c.highlight)
            )
            for ((pair, p) in pairs) {
                val ratio = contrast(p.first, p.second)
                assertTrue("$name $pair $ratio", ratio >= 4.5)
            }
        }
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }
}
