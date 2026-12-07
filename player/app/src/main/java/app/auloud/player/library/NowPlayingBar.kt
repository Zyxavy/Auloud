package app.auloud.player.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.auloud.player.R
import app.auloud.player.playback.PlaybackController
import app.auloud.player.playback.PlaybackState
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.OnAirChip
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * RD4: which book the Now playing tab opens. A book route that is already
 * open wins; otherwise the book loaded in the playback service. Null means
 * the tab is disabled (nothing loaded, nothing open).
 */
fun nowPlayingTarget(loadedBookId: String?, openBookId: String?): String? = openBookId ?: loadedBookId

internal data class NowPlayingState(
    val isConnected: Boolean = false,
    val isPlaying: Boolean = false,
    val chapterTitle: String = ""
)

internal fun Flow<PlaybackState>.nowPlayingState(): Flow<NowPlayingState> =
    distinctUntilChanged { old, new ->
        old.isConnected == new.isConnected &&
            old.isPlaying == new.isPlaying &&
            old.chapterTitle == new.chapterTitle
    }.map { NowPlayingState(it.isConnected, it.isPlaying, it.chapterTitle) }

/**
 * RD4: a controller for the bar, connected only while a book is loaded (the
 * caller passes the monitor's value) and released when that stops being true
 * or the Library leaves composition. With nothing loaded it returns null and
 * never binds or starts the service.
 */
@Composable
fun rememberBarController(loadedBookId: String?): PlaybackController? {
    if (loadedBookId == null) return null
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val controller = remember(loadedBookId) { PlaybackController(appContext, scope) }
    DisposableEffect(controller) {
        controller.connect()
        onDispose { controller.release() }
    }
    return controller
}

/** RD4: mini player. Tapping the bar opens the book; the 48 dp button toggles playback in place. */
@Composable
fun NowPlayingBar(
    book: BookUiModel,
    chapterTitle: String,
    isPlaying: Boolean,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(modifier = modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f).clickable(role = Role.Button, onClick = onOpen),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BookCover(book, Modifier.size(width = 40.dp, height = 60.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (chapterTitle.isNotEmpty()) {
                        Text(
                            chapterTitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isPlaying) OnAirChip(Modifier.padding(top = 4.dp))
                }
            }
            AppBarAction(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow,
                if (isPlaying) "Pause" else "Play",
                onToggle
            )
        }
    }
}
