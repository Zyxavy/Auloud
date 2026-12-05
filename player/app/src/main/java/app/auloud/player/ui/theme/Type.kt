package app.auloud.player.ui.theme

import android.graphics.Typeface as AndroidTypeface
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.Typeface
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.auloud.player.R

// DESIGN.md type scale. Source Serif 4 (OFL-1.1) is bundled; Roboto and
// Roboto Condensed are the system faces, so API 24 needs nothing extra.

val SourceSerif4 = FontFamily(
    Font(R.font.source_serif_4_regular, FontWeight.Normal),
    Font(R.font.source_serif_4_italic, FontWeight.Normal, FontStyle.Italic),
    Font(R.font.source_serif_4_semibold, FontWeight.SemiBold)
)

/** The "cue" role: speaker names, the On air chip. System condensed bold. */
val CueFamily: FontFamily by lazy {
    FontFamily(Typeface(AndroidTypeface.create("sans-serif-condensed", AndroidTypeface.BOLD)))
}

val CueTextStyle: TextStyle
    get() = TextStyle(
        fontFamily = CueFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.06.em
    )

/** The "reader" role at its 18 sp default; the reader overrides size by user choice. */
val ReaderTextStyle = TextStyle(
    fontFamily = SourceSerif4,
    fontWeight = FontWeight.Normal,
    fontSize = 18.sp,
    lineHeight = 29.sp
)

fun auloudTypography(): Typography {
    val base = Typography()
    val display = TextStyle(
        fontFamily = SourceSerif4, fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp, lineHeight = 40.sp
    )
    val headline = display.copy(fontSize = 24.sp, lineHeight = 32.sp)
    return base.copy(
        displaySmall = display,
        headlineLarge = display,
        headlineMedium = headline,
        headlineSmall = headline,
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Medium, fontSize = 20.sp, lineHeight = 28.sp),
        bodyLarge = base.bodyLarge.copy(fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
    )
}
