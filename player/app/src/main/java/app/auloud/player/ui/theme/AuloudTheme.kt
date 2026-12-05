package app.auloud.player.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember

/** RD1: the app theme (DESIGN.md, direction On Air). Static schemes, no Dynamic Color. */
@Composable
fun AuloudTheme(
    mode: ThemeMode = ThemeMode.System,
    content: @Composable () -> Unit
) {
    val dark = useDarkTheme(mode, isSystemInDarkTheme())
    val typography = remember { auloudTypography() }
    CompositionLocalProvider(LocalAuloudExtraColors provides auloudExtraColors(dark)) {
        MaterialTheme(
            colorScheme = auloudColorScheme(dark),
            typography = typography,
            shapes = AuloudShapes,
            content = content
        )
    }
}
