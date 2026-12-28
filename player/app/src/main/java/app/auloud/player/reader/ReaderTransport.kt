package app.auloud.player.reader

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.auloud.player.playback.PdfSpeaking
import app.auloud.player.playback.SpeedButton
import app.auloud.player.playback.TransportRow
import app.auloud.player.playback.speedLabel

class ReaderPlayback(
    val playing: Boolean,
    val toggle: () -> Unit,
    val previous: () -> Unit,
    val next: () -> Unit,
    val canPrevious: Boolean,
    val canNext: Boolean,
    val speed: Float,
    val changeSpeed: () -> Unit,
    val preparing: Boolean = false
)

// Preview sentence IDs restart on each physical page. Ignore trailing whitespace.
internal fun PdfSpeaking.hasNextSentence(): Boolean =
    (range.last + 1 until text.length).any { !text[it].isWhitespace() }

@Composable
internal fun ReaderTransport(
    playback: ReaderPlayback, modifier: Modifier = Modifier, onPlayPause: () -> Unit = playback.toggle
) {
    Surface(
        modifier = modifier.padding(vertical = 6.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 4.dp
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TransportRow(
                isPlaying = playback.playing,
                enabled = !playback.preparing || playback.playing,
                canPrevious = playback.canPrevious,
                canNext = playback.canNext,
                onPrevious = playback.previous,
                onPlayPause = onPlayPause,
                onNext = playback.next,
                modifier = Modifier.width(160.dp),
                playSize = 48.dp
            )
            SpeedButton(playback.speed, playback.changeSpeed, Modifier.semantics {
                contentDescription = "Playback speed, ${speedLabel(playback.speed)}"
            })
        }
    }
}
