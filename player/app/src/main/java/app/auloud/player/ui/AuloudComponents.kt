package app.auloud.player.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.auloud.player.R
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.CueTextStyle
import app.auloud.player.ui.theme.ThemeMode

// RD2 building blocks (DESIGN.md "Components"). Colors, shapes and type come
// from the theme; the only literals here are DESIGN.md's spacing steps.

/** A vendored Material Symbol (Outlined) tinted with the current content color. */
@Composable
fun AuloudIcon(
    @DrawableRes id: Int,
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    Icon(painterResource(id), contentDescription, modifier)
}

/** A 48 dp icon-only action. The description is required, never null. */
@Composable
fun AppBarAction(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    IconButton(onClick = onClick, modifier = modifier, enabled = enabled) {
        AuloudIcon(icon, contentDescription)
    }
}

/** Set while the navigation rail is collapsed: shows a menu button at the start of every top app bar. */
val LocalShowNavigation = staticCompositionLocalOf<(() -> Unit)?> { null }

/**
 * Top app bar: optional back arrow, title, actions. 64 dp, background color,
 * no scroll shadow, a 1 dp hairline underneath. Insets stay with the host
 * (MainActivity already applies safeDrawing).
 */
@Composable
fun AuloudTopAppBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Column(modifier = modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) {
        // A plain Row, not M3 TopAppBar: its internal title placement (own height,
        // baseline math) left the title off the icons' centerline.
        Row(
            modifier = Modifier.fillMaxWidth().height(64.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val showNavigation = LocalShowNavigation.current
            if (showNavigation != null) AppBarAction(R.drawable.ic_menu, "Show navigation", showNavigation)
            if (onBack != null) {
                AppBarAction(R.drawable.ic_arrow_back, "Back", onBack)
            } else if (showNavigation == null) {
                Spacer(Modifier.width(16.dp))
            }
            Text(
                title,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                actions()
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    )
}

/** 56 dp row (72 dp with supporting text): leading icon, label, supporting text. */
@Composable
fun AuloudListRow(
    label: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    supporting: String? = null,
    trailing: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = if (supporting == null) 56.dp else 72.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (icon != null) {
            AuloudIcon(icon, null, Modifier.size(24.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (supporting != null) {
                Text(
                    supporting,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        trailing?.invoke()
    }
}

/** Headline, one plain sentence, one primary action. */
@Composable
fun EmptyState(
    headline: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null
) {
    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (icon != null) {
            AuloudIcon(icon, null, Modifier.size(48.dp))
            Spacer(Modifier.height(16.dp))
        }
        Text(headline, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAction, modifier = Modifier.height(48.dp)) { Text(actionLabel) }
    }
}

/** DESIGN.md "The lamp": primaryContainer chip with an 8 dp lamp dot. Shown only while audio plays; never animated. */
@Composable
fun OnAirChip(modifier: Modifier = Modifier, label: String = "On air") {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Row(
            modifier = Modifier.padding(PaddingValues(horizontal = 8.dp, vertical = 4.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
            Text(label, style = CueTextStyle)
        }
    }
}

/** Status chip: secondaryContainer with the word, so state never rides on color alone. */
@Composable
fun StatusChip(status: BookStatus, modifier: Modifier = Modifier) = TextChip(status.label, modifier)

/** The status chip for any short word (chapter rows). */
@Composable
fun TextChip(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Text(
            text = text,
            style = CueTextStyle,
            modifier = Modifier.padding(PaddingValues(horizontal = 8.dp, vertical = 4.dp))
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun BlocksPreviewLight() = BlocksPreview(ThemeMode.Light)

@Preview(showBackground = true)
@Composable
private fun BlocksPreviewDark() = BlocksPreview(ThemeMode.Dark)

@Preview(showBackground = true, fontScale = 1.3f)
@Composable
private fun SettingsRowLargeText() = AuloudTheme(ThemeMode.Light) {
    Surface(color = MaterialTheme.colorScheme.background) {
        AuloudListRow(
            "Keep playing with the screen off",
            icon = R.drawable.ic_settings,
            supporting = "Stops the tablet from pausing Auloud to save battery"
        )
    }
}

@Composable
private fun BlocksPreview(mode: ThemeMode) {
    AuloudTheme(mode) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column {
                AuloudTopAppBar(
                    title = "Chapters",
                    onBack = {},
                    actions = { AppBarAction(R.drawable.ic_settings, "Settings", {}) }
                )
                SectionHeader("Playback")
                AuloudListRow("Speed", icon = R.drawable.ic_settings, supporting = "1.0x")
                StatusChip(BookStatus.PartlyMade, Modifier.padding(16.dp))
                EmptyState(
                    headline = "Add your first book",
                    body = "Import an EPUB from this tablet, copy a book folder, or receive one from Scribe over Wi-Fi.",
                    actionLabel = "Add book",
                    onAction = {},
                    icon = R.drawable.ic_menu_book
                )
            }
        }
    }
}
