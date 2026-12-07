package app.auloud.player.playback

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.auloud.player.R
import app.auloud.player.library.BookUiModel
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.OnAirChip
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.ThemeMode

// RD5b: building blocks for the listen-first book screen. Not wired yet (RD5c).

/** Media time left in the book (not divided by playback speed). */
fun bookTimeLeftMs(durationsMs: List<Long>, chapterIndex: Int, positionMs: Long): Long {
    if (chapterIndex !in durationsMs.indices) return 0L
    val current = (durationsMs[chapterIndex] - positionMs).coerceAtLeast(0L)
    return current + durationsMs.drop(chapterIndex + 1).sum()
}

fun formatTimeLeft(ms: Long): String {
    val totalMinutes = ms.coerceAtLeast(0L) / 60_000L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours > 0L && minutes == 0L -> "$hours h left"
        hours > 0L -> "$hours h $minutes min left"
        minutes > 0L -> "$minutes min left"
        else -> "Less than a minute left"
    }
}

enum class RailStyle { Segments, Continuous }

/** Past this many chapters the segments would be slivers, so draw one bar. */
fun railStyleFor(chapterCount: Int): RailStyle =
    if (chapterCount > 150) RailStyle.Continuous else RailStyle.Segments

@Composable
fun ChapterRail(
    durationsMs: List<Long>,
    chapterIndex: Int,
    positionMs: Long,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val heard = colors.secondary
    val current = colors.primary
    val rest = colors.surfaceVariant
    val count = durationsMs.size
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
            .semantics { contentDescription = "Chapter ${chapterIndex + 1} of $count" }
    ) {
        if (count == 0) return@Canvas
        val h = size.height
        if (railStyleFor(count) == RailStyle.Segments) {
            val gap = 2.dp.toPx()
            val smallest = durationsMs.filter { it > 0L }.minOrNull() ?: 1L
            val weights = durationsMs.map { (if (it > 0L) it else smallest).toFloat() }
            val unit = (size.width - gap * (count - 1)).coerceAtLeast(0f) / weights.sum()
            var x = 0f
            weights.forEachIndexed { i, w ->
                val color = when {
                    i < chapterIndex -> heard
                    i == chapterIndex -> current
                    else -> rest
                }
                drawRect(color, Offset(x, 0f), Size(w * unit, h))
                x += w * unit + gap
            }
        } else {
            val total = durationsMs.sum().coerceAtLeast(1L)
            val before = durationsMs.take(chapterIndex.coerceIn(0, count)).sum()
            val into = if (chapterIndex in durationsMs.indices) {
                positionMs.coerceIn(0L, durationsMs[chapterIndex])
            } else 0L
            val x = size.width * ((before + into).toFloat() / total).coerceIn(0f, 1f)
            val marker = 2.dp.toPx()
            drawRect(rest, Offset.Zero, Size(size.width, h))
            drawRect(heard, Offset.Zero, Size(x, h))
            drawRect(current, Offset((x - marker / 2).coerceIn(0f, size.width - marker), 0f), Size(marker, h))
        }
    }
}

internal class TimeSkips(val back: () -> Unit, val forward: () -> Unit)

@Composable
internal fun TransportRow(
    isPlaying: Boolean,
    enabled: Boolean,
    canPrevious: Boolean,
    canNext: Boolean,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    playSize: Dp = 80.dp,
    timeSkips: TimeSkips? = null
) {
    val stepUnit = if (timeSkips == null) "sentence" else "chapter"
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onPrevious, enabled = enabled && canPrevious, modifier = Modifier.size(48.dp)) {
            AuloudIcon(R.drawable.ic_skip_previous, "Previous $stepUnit")
        }
        if (timeSkips != null) {
            IconButton(onClick = timeSkips.back, enabled = enabled, modifier = Modifier.size(48.dp)) {
                AuloudIcon(R.drawable.ic_replay_30, "Back 30 seconds")
            }
        }
        FilledIconButton(onClick = onPlayPause, enabled = enabled, modifier = Modifier.size(playSize)) {
            AuloudIcon(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow,
                if (isPlaying) "Pause" else "Play"
            )
        }
        if (timeSkips != null) {
            IconButton(onClick = timeSkips.forward, enabled = enabled, modifier = Modifier.size(48.dp)) {
                AuloudIcon(R.drawable.ic_forward_30, "Forward 30 seconds")
            }
        }
        IconButton(onClick = onNext, enabled = enabled && canNext, modifier = Modifier.size(48.dp)) {
            AuloudIcon(R.drawable.ic_skip_next, "Next $stepUnit")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlaybackChips(
    speed: Float,
    onSpeed: () -> Unit,
    sleepRemainingMs: Long?,
    onSleep: () -> Unit,
    onOpenVoices: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(selected = false, onClick = onSpeed, label = { Text(speedLabel(speed)) })
        FilterChip(
            selected = sleepRemainingMs != null,
            onClick = onSleep,
            label = { Text(sleepLabel(sleepRemainingMs)) }
        )
        if (onOpenVoices != null) {
            FilterChip(selected = false, onClick = onOpenVoices, label = { Text("Voices") })
        }
    }
}

@Composable
fun ListenPane(
    book: BookUiModel,
    state: PlaybackState,
    durationsMs: List<Long>,
    compact: Boolean,
    speed: Float,
    sleepRemainingMs: Long?,
    onPrevious: () -> Unit,
    onBack30: () -> Unit,
    onPlayPause: () -> Unit,
    onForward30: () -> Unit,
    onNext: () -> Unit,
    onSpeed: () -> Unit,
    onSleep: () -> Unit,
    onOpenVoices: (() -> Unit)?,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier
) {
    val chapterText = when {
        !state.isConnected || state.chapterCount == 0 -> "Loading chapters..."
        state.chapterTitle.isNotBlank() -> state.chapterTitle
        else -> "Chapter ${state.chapterIndex + 1} of ${state.chapterCount}"
    }
    val pad = if (compact) 16.dp else 24.dp
    Column(
        modifier = modifier.fillMaxWidth().padding(pad),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (!compact) {
            // One TalkBack stop: cover, title, author.
            Column(
                modifier = Modifier.semantics(mergeDescendants = true) {},
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                PlayerCover(book)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(book.title, style = MaterialTheme.typography.headlineSmall)
                    Text(book.author ?: "Unknown author", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Text(chapterText, style = MaterialTheme.typography.titleMedium)
        if (!compact && state.isPlaying) OnAirChip()
        TransientNotice(message = state.skipNotice, onDismiss = onDismissNotice)
        ChapterRail(durationsMs, state.chapterIndex, state.positionMs)
        // One TalkBack stop: position, length and time left.
        Row(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "${formatMmSs(state.positionMs)} / ${formatMmSs(state.durationMs)}",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                formatTimeLeft(bookTimeLeftMs(durationsMs, state.chapterIndex, state.positionMs)),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        TransportRow(
            isPlaying = state.isPlaying,
            enabled = state.isConnected,
            canPrevious = state.chapterCount > 0 && state.chapterIndex > 0,
            canNext = state.chapterCount > 0 && state.chapterIndex < state.chapterCount - 1,
            onPrevious = onPrevious,
            onPlayPause = onPlayPause,
            onNext = onNext,
            playSize = if (compact) 56.dp else 80.dp,
            timeSkips = TimeSkips(onBack30, onForward30)
        )
        if (!state.isConnected) Text("Connecting...", style = MaterialTheme.typography.bodySmall)
        PlaybackChips(speed, onSpeed, sleepRemainingMs, onSleep, onOpenVoices)
    }
}

@Preview(showBackground = true)
@Composable
private fun ListenPaneFullLight() = ListenPanePreview(ThemeMode.Light, compact = false)

@Preview(showBackground = true)
@Composable
private fun ListenPaneFullDark() = ListenPanePreview(ThemeMode.Dark, compact = false)

@Preview(showBackground = true, fontScale = 1.3f)
@Composable
private fun ListenPaneFullLargeText() = ListenPanePreview(ThemeMode.Light, compact = false)

@Preview(showBackground = true)
@Composable
private fun ListenPaneCompactLight() = ListenPanePreview(ThemeMode.Light, compact = true)

@Preview(showBackground = true)
@Composable
private fun ListenPaneCompactDark() = ListenPanePreview(ThemeMode.Dark, compact = true)

@Composable
private fun ListenPanePreview(mode: ThemeMode, compact: Boolean) {
    val durations = listOf(600_000L, 900_000L, 1_200_000L, 300_000L)
    AuloudTheme(mode) {
        Surface(color = MaterialTheme.colorScheme.background) {
            ListenPane(
                book = BookUiModel("b", "Sample Book", "A. Writer", null, 3_000_000L, 0.3f, false, "dir"),
                state = PlaybackState(
                    isPlaying = true, chapterIndex = 1, chapterTitle = "Chapter two",
                    positionMs = 120_000L, durationMs = 900_000L, chapterCount = 4, isConnected = true
                ),
                durationsMs = durations,
                compact = compact,
                speed = 1.25f,
                sleepRemainingMs = 600_000L,
                onPrevious = {}, onBack30 = {}, onPlayPause = {}, onForward30 = {}, onNext = {},
                onSpeed = {}, onSleep = {}, onOpenVoices = {}, onDismissNotice = {}
            )
        }
    }
}
