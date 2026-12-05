package app.auloud.player.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// DESIGN.md "On Air" palette. Static schemes only: Dynamic Color needs API 31
// and the Player supports API 24. Tertiary and the inverse and container
// steps not listed in DESIGN.md are derived from the same hues and checked
// for contrast in AuloudThemeTest. The reader palette (with sepia) is below.

private val LightScheme = lightColorScheme(
    primary = Color(0xFF8E2F1C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDAD0),
    onPrimaryContainer = Color(0xFF3A0A02),
    inversePrimary = Color(0xFFFFB4A2),
    secondary = Color(0xFF6B5A33),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF3E1B6),
    onSecondaryContainer = Color(0xFF251A00),
    tertiary = Color(0xFF56601F),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFDAE6A0),
    onTertiaryContainer = Color(0xFF1A1E00),
    background = Color(0xFFF7F2EA),
    onBackground = Color(0xFF221B16),
    surface = Color(0xFFFFFCF7),
    onSurface = Color(0xFF221B16),
    surfaceVariant = Color(0xFFECE3D6),
    onSurfaceVariant = Color(0xFF5A4E44),
    surfaceTint = Color(0xFF8E2F1C),
    inverseSurface = Color(0xFF382F2A),
    inverseOnSurface = Color(0xFFFBEEE5),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF8C7E72),
    outlineVariant = Color(0xFFD9CBBD),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFFFCF7),
    surfaceDim = Color(0xFFE0D8CC),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAF5EC),
    surfaceContainer = Color(0xFFF3ECE2),
    surfaceContainerHigh = Color(0xFFEDE5D9),
    surfaceContainerHighest = Color(0xFFE7DED1)
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFFFFB4A2),
    onPrimary = Color(0xFF5C1A0B),
    primaryContainer = Color(0xFF74291A),
    onPrimaryContainer = Color(0xFFFFDAD0),
    inversePrimary = Color(0xFF8E2F1C),
    secondary = Color(0xFFDCC497),
    onSecondary = Color(0xFF3B2F10),
    secondaryContainer = Color(0xFF53452A),
    onSecondaryContainer = Color(0xFFF8E1B2),
    tertiary = Color(0xFFC0CC82),
    onTertiary = Color(0xFF2D3400),
    tertiaryContainer = Color(0xFF404A0E),
    onTertiaryContainer = Color(0xFFDAE6A0),
    background = Color(0xFF16110E),
    onBackground = Color(0xFFEDE0D6),
    surface = Color(0xFF1E1814),
    onSurface = Color(0xFFEDE0D6),
    surfaceVariant = Color(0xFF3A302A),
    onSurfaceVariant = Color(0xFFD4C3B6),
    surfaceTint = Color(0xFFFFB4A2),
    inverseSurface = Color(0xFFEDE0D6),
    inverseOnSurface = Color(0xFF382F2A),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    outline = Color(0xFF9D8D81),
    outlineVariant = Color(0xFF50443B),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF3D332D),
    surfaceDim = Color(0xFF16110E),
    surfaceContainerLowest = Color(0xFF110C09),
    surfaceContainerLow = Color(0xFF1A1511),
    surfaceContainer = Color(0xFF272019),
    surfaceContainerHigh = Color(0xFF312923),
    surfaceContainerHighest = Color(0xFF3C342D)
)

fun auloudColorScheme(dark: Boolean): ColorScheme = if (dark) DarkScheme else LightScheme

/** DESIGN.md roles Material has no slot for: the playing sentence and its cue. */
@Immutable
data class AuloudExtraColors(val highlight: Color, val cue: Color)

fun auloudExtraColors(dark: Boolean): AuloudExtraColors =
    if (dark) AuloudExtraColors(Color(0xFF4A3420), Color(0xFFFFB4A2))
    else AuloudExtraColors(Color(0xFFF6D9A8), Color(0xFF8E2F1C))

val LocalAuloudExtraColors = staticCompositionLocalOf { auloudExtraColors(dark = false) }

/** RD6a: the reader surface palette. Sepia (DESIGN.md) is light even in the dark app theme. */
@Immutable
data class ReaderColors(
    val background: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val highlight: Color,
    val cue: Color,
    // Dialogue sentences: the secondary (brass) accent; DESIGN.md names no dialogue color and primary is reserved for the lamp.
    val dialogue: Color
)

fun readerColors(dark: Boolean, sepia: Boolean): ReaderColors {
    if (sepia) {
        return ReaderColors(
            background = Color(0xFFF1E4CC),
            onSurface = Color(0xFF3B2E22),
            onSurfaceVariant = Color(0xFF6A5642),
            highlight = Color(0xFFE3C48C),
            cue = Color(0xFF86301E),
            dialogue = Color(0xFF5A4A28) // darker brass: secondary is 3.9:1 on the sepia highlight
        )
    }
    val scheme = auloudColorScheme(dark)
    val extra = auloudExtraColors(dark)
    return ReaderColors(scheme.background, scheme.onSurface, scheme.onSurfaceVariant, extra.highlight, extra.cue, scheme.secondary)
}
