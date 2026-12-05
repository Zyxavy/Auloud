package app.auloud.player.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// RD5b: layout shell for the listen-first book screen. Not wired yet (RD5c).

enum class BookPaneLayout { PlayerOnly, SideBySide, Stacked }

fun bookPaneLayoutFor(widthDp: Int, readAlong: Boolean): BookPaneLayout = when {
    !readAlong -> BookPaneLayout.PlayerOnly
    widthDp >= 840 -> BookPaneLayout.SideBySide
    else -> BookPaneLayout.Stacked
}

/** [reader] is composed only while [readAlong] is true, so no chapter text loads while it is hidden. */
@Composable
fun BookLayout(
    readAlong: Boolean,
    player: @Composable (compact: Boolean) -> Unit,
    reader: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    // Content-area width (navigation rail already subtracted), not the screen width.
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        when (bookPaneLayoutFor(maxWidth.value.toInt(), readAlong)) {
            BookPaneLayout.PlayerOnly -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    player(false)
                }
            }
            BookPaneLayout.SideBySide -> Row(Modifier.fillMaxSize()) {
                Column(Modifier.width(400.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    player(false)
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceVariant))
                Box(Modifier.weight(1f).fillMaxHeight()) { reader() }
            }
            BookPaneLayout.Stacked -> Column(Modifier.fillMaxSize()) {
                player(true)
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.surfaceVariant))
                Box(Modifier.weight(1f).fillMaxWidth()) { reader() }
            }
        }
    }
}
