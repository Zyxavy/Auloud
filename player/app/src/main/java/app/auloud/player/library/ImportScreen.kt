package app.auloud.player.library

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.auloud.player.ui.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import app.auloud.player.ui.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import app.auloud.player.playback.LoadedBookMonitor
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PdfSpeechPage
import app.auloud.player.playback.PdfSpeechRequest
import app.auloud.player.playback.PdfSpeechResumeOutcome
import app.auloud.player.playback.PdfSpeechResumeRecord
import app.auloud.player.playback.PlaybackIntents
import app.auloud.player.playback.PlaybackState
import app.auloud.player.playback.VoiceWarmer
import app.auloud.player.playback.nextSpeed
import app.auloud.player.reader.ReaderPlayback
import app.auloud.player.reader.hasNextSentence
import app.auloud.player.settings.PrefsReaderModeStore
import kotlinx.coroutines.flow.MutableStateFlow
import app.auloud.player.playback.PrefsPdfSpeechResumeStore
import app.auloud.player.playback.pdfPreviewResumeCandidate
import app.auloud.player.playback.resumePdfSpeech
import app.auloud.player.reader.OriginalPdfSource
import app.auloud.player.reader.PdfSelection
import app.auloud.player.reader.extractPdfGlyphs
import app.auloud.player.reader.stagedPdfGlyphs
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.openPdfPages
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.auloud.player.reader.OriginalPdfView
import app.auloud.player.ui.TextButton
import app.auloud.player.R
import app.auloud.player.ingest.ImportPhase
import app.auloud.player.ingest.ImportReport
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.ui.EmptyState
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.ThemeMode
import java.io.File
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DocumentImportScreen(
    state: ImportUiState,
    preview: PdfPreview?,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onReselect: () -> Unit
) {
    val recoverable = state is ImportUiState.Failed || state == ImportUiState.Cancelled
    if (preview == null && !recoverable) {
        ImportScreen(state, onCancel, onDismiss)
        return
    }
    Column(Modifier.fillMaxSize()) {
        if (preview == null || recoverable || state.isActive) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when (state) {
                    is ImportUiState.Copying -> if (state.bytes == 0L) "Opening PDF" else "Copying ${state.bytes / 1024} KB"
                    is ImportUiState.Importing -> state.phase?.label() ?: "Preparing chapter ${state.chaptersDone}"
                    is ImportUiState.Succeeded -> "Added to library"
                    is ImportUiState.AlreadyInLibrary -> "Already in library"
                    is ImportUiState.Failed -> state.details.firstOrNull() ?: state.headline
                    ImportUiState.Cancelled -> "Adding stopped"
                    ImportUiState.Idle -> ""
                },
                Modifier.weight(1f),
                maxLines = 3
            )
            if (recoverable) {
                TextButton(onClick = onRetry) { Text("Retry") }
                TextButton(onClick = onReselect) { Text("Reselect") }
            }
            if (state.isActive) TextButton(onClick = onCancel) { Text("Cancel") }
            else TextButton(onClick = onDismiss) { Text("Close") }
        }
        if (preview != null) key(preview) {
            val context = LocalContext.current.applicationContext
            val source = preview.source
            val copy = preview.privateCopy
            val id = source.viewportId
            LaunchedEffect(context) {
                PdfSpeechBridge.attachStore(PrefsPdfSpeechResumeStore.fromContext(context))
            }
            val scope = rememberCoroutineScope()
            val status by PdfSpeechBridge.state.collectAsState()
            val persisted by PdfSpeechBridge.lastAudible.collectAsState()
            val spokenWord by app.auloud.player.playback.StreamSidMonitor.wordRange.collectAsState()
            val current = status?.takeIf { it.id == id }
            val isSpeechActive = current != null && current.error == null
            val resumable = pdfPreviewResumeCandidate(id, status, persisted)
            val loaded by LoadedBookMonitor.bookId.collectAsState()
            val idle = loaded == null && status == null
            LaunchedEffect(id, idle) {
                if (idle) VoiceWarmer.warm(context, manifest = null)
            }
            val controller = rememberBarController(status?.takeIf { it.error == null }?.id ?: loaded)
            var speed by remember(id) { mutableStateOf(PrefsReaderModeStore.fromContext(context).playbackSpeed()) }
            // Keep the collector in composition while the media controller connects and releases.
            val disconnected = remember { MutableStateFlow(PlaybackState()) }
            val playback by (controller?.state ?: disconnected).collectAsState()
            var resumeState by remember { mutableStateOf<PdfResumeUiState>(PdfResumeUiState.Idle) }
            var resumeJob by remember { mutableStateOf<Job?>(null) }

            LaunchedEffect(isSpeechActive, current?.error) {
                if (isSpeechActive) {
                    resumeState = PdfResumeUiState.Idle
                } else if (current?.error != null && resumeState == PdfResumeUiState.Starting) {
                    resumeState = PdfResumeUiState.Idle
                }
            }
            LaunchedEffect(resumeState) {
                if (resumeState == PdfResumeUiState.Starting) {
                    delay(3_000L)
                    if (resumeState == PdfResumeUiState.Starting) {
                        resumeState = PdfResumeUiState.Idle
                    }
                }
            }

            fun startResume(record: PdfSpeechResumeRecord) {
                if (id == null) return
                resumeJob?.cancel()
                resumeState = PdfResumeUiState.Checking
                resumeJob = scope.launch {
                    val outcome = resumePdfSpeech(
                        sessionId = id,
                        record = record,
                        readPageCount = {
                            withContext(Dispatchers.IO) { readPreviewPageCount(context, source, copy) }
                        },
                        extractSelection = { number ->
                            withContext(Dispatchers.IO) {
                                extractPreviewSelection(context, source, copy, number)
                            }
                        },
                        extractPage = { number ->
                            PdfSpeechPage.from(extractPreviewSelection(context, source, copy, number))
                        },
                        runIfValid = preview::ifValid,
                        startService = { token ->
                            PlaybackIntents.startFromReader(context, PlaybackIntents.playPdf(context, token))
                        }
                    )
                    resumeState = when (outcome) {
                        PdfSpeechResumeOutcome.Started -> PdfResumeUiState.Starting
                        PdfSpeechResumeOutcome.Superseded -> PdfResumeUiState.Idle
                        is PdfSpeechResumeOutcome.Mismatch -> PdfResumeUiState.Notice(outcome.message, offerReselect = true)
                        is PdfSpeechResumeOutcome.Unavailable -> PdfResumeUiState.Notice(outcome.message, offerReselect = true)
                        is PdfSpeechResumeOutcome.Denied -> PdfResumeUiState.Notice(outcome.message, offerReselect = false)
                    }
                }
            }

            if (isSpeechActive) {
                if (current?.preparing == true) Text("Preparing speech")
                if (current?.retryAvailable == true && !playback.isPlaying) {
                    Text("Speech stopped responding. Press Play to retry.")
                }
            } else {
                val speechError = current?.error
                if (speechError != null) {
                    Text(speechError)
                }
                val notice = resumeState as? PdfResumeUiState.Notice
                if (notice != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(notice.message, Modifier.weight(1f))
                        if (notice.offerReselect && !recoverable) {
                            TextButton(onClick = onReselect) { Text("Reselect") }
                        }
                    }
                }
                if (resumable != null) {
                    val busy = resumeState == PdfResumeUiState.Checking || resumeState == PdfResumeUiState.Starting
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            when (resumeState) {
                                PdfResumeUiState.Checking -> "Checking page ${resumable.page}..."
                                PdfResumeUiState.Starting -> "Starting speech..."
                                else -> "Last listened on page ${resumable.page}"
                            },
                            Modifier.weight(1f)
                        )
                        TextButton(enabled = !busy, onClick = { startResume(resumable) }) {
                            Text("Resume listening")
                        }
                    }
                }
            }
            OriginalPdfView(
                source = source,
                audioPage = current?.speaking?.page,
                onExit = if (state.isActive || recoverable) null else onDismiss,
                playback = if (controller != null && current?.hasControls == true) {
                    val speech = current.speaking
                    ReaderPlayback(
                        playing = playback.isPlaying,
                        toggle = controller::togglePlayPause,
                        previous = { speech?.let { controller.stepLiveSentence(current.id, it.page, -1) } },
                        next = { speech?.let { controller.stepLiveSentence(current.id, it.page, 1) } },
                        canPrevious = speech != null && speech.sid > 1,
                        canNext = speech?.hasNextSentence() == true,
                        speed = speed,
                        changeSpeed = {
                            speed = nextSpeed(speed)
                            controller.setSpeed(speed)
                        }
                    )
                } else null,
                playing = playback.isPlaying,
                speaking = current?.speaking?.takeIf { !playback.isConnected || playback.isPlaying },
                word = spokenWord?.takeIf { it.bookId == id && it.chapterPos == current?.speaking?.page }?.text,
                onPreviewRead = read@{ page, count, passage ->
                    val map = passage.selection ?: return@read false
                    if (id == null || page !in 1..count) return@read false
                    val first = PdfSpeechPage.from(map) ?: return@read false
                    val sid = first.sidAt(passage.offset) ?: return@read false
                    resumeJob?.cancel()
                    resumeState = PdfResumeUiState.Idle
                    val request = PdfSpeechRequest(id, page, sid, count, first) { number ->
                        PdfSpeechPage.from(extractPreviewSelection(context, source, copy, number))
                    }
                    var started = false
                    preview.ifValid {
                        val token = PdfSpeechBridge.offer(request)
                        started = PlaybackIntents.startFromReader(context, PlaybackIntents.playPdf(context, token))
                        if (!started) PdfSpeechBridge.discard(token)
                    }
                    if (!started) request.close()
                    started
                },
                onManualPage = {},
                initialPage = preview.page,
                onViewportDrawn = { preview.handoffState.lastDrawn = it },
                onFrame = { page, _ -> preview.shown(page) },
                onOpenFailure = { preview.ifValid { if (state.isActive) onCancel() } }
            )
        } else {
            ImportScreen(state, onCancel, onDismiss, Modifier.weight(1f))
        }
    }
}

private sealed interface PdfResumeUiState {
    data object Idle : PdfResumeUiState
    data object Checking : PdfResumeUiState
    data object Starting : PdfResumeUiState
    data class Notice(val message: String, val offerReselect: Boolean) : PdfResumeUiState
}

private suspend fun extractPreviewSelection(
    context: Context,
    source: OriginalPdfSource,
    copy: File?,
    page: Int
): PdfSelection {
    val glyphs = if (copy != null && copy.isFile) {
        stagedPdfGlyphs(context, copy, page)
    } else {
        extractPdfGlyphs(context, source, page)
    }
    return PdfSelection(glyphs)
}

private suspend fun readPreviewPageCount(
    context: Context,
    source: OriginalPdfSource,
    copy: File?
): Int {
    val renderer = if (copy != null && copy.isFile) {
        openPdfPages(context, FileBundleStorage(), copy.path)
    } else {
        openPdfPages(context, source.storage, source.path)
    }
    return try {
        renderer.pageCount
    } finally {
        renderer.close()
    }
}

/**
 * IN8: EPUB import progress + result screen (Slice 9).
 *
 * Pure content like [VoiceAuditionScreen]: state in, callbacks out, no
 * ViewModel owned here. The caller shows this while the import state is
 * not [ImportUiState.Idle] and hides it on dismiss. Keep scrolling simple
 * (one scroll column; the Tab E is slow).
 */
@Composable
fun ImportScreen(
    state: ImportUiState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (state is ImportUiState.Succeeded) {
        SucceededContent(state, onDismiss, modifier)
        return
    }
    when (state) {
        ImportUiState.Idle, is ImportUiState.Succeeded -> Unit
        is ImportUiState.Copying -> CopyingContent(state.displayName, state.bytes, onCancel, modifier)
        is ImportUiState.Importing -> ImportingContent(state, onCancel, modifier)
        is ImportUiState.AlreadyInLibrary -> EmptyState(
            headline = "Already in your library",
            body = "This book was added before, so nothing changed.",
            actionLabel = "Done",
            onAction = onDismiss,
            modifier = modifier
        )
        is ImportUiState.Failed -> FailedContent(state, onDismiss, modifier)
        ImportUiState.Cancelled -> EmptyState(
            headline = "Adding cancelled",
            body = "Nothing was added to your library.",
            actionLabel = "Close",
            onAction = onDismiss,
            modifier = modifier
        )
    }
}

/** RD7b: app bar plus a centered, width-capped column shared by the two progress states. */
@Composable
private fun ProgressFrame(
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier.fillMaxSize()) {
        AuloudTopAppBar(title = "Adding book")
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                content = content
            )
        }
    }
}

@Composable
private fun CopyingContent(displayName: String, bytes: Long, onCancel: () -> Unit, modifier: Modifier) = ProgressFrame(modifier) {
    Text(text = displayName, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    Spacer(Modifier.height(16.dp))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(8.dp))
    Text(text = if (bytes > 0) "Copying ${bytes / 1024} KB" else "Copying...", style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(16.dp))
    OutlinedButton(onClick = onCancel) { Text("Cancel") }
}

@Composable
private fun ImportingContent(
    state: ImportUiState.Importing,
    onCancel: () -> Unit,
    modifier: Modifier
) = ProgressFrame(modifier) {
    Text(
        text = state.displayName,
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center
    )
    Spacer(Modifier.height(16.dp))
    if (state.totalChapters > 0) {
        LinearProgressIndicator(
            progress = {
                state.chaptersDone.toFloat() / state.totalChapters.toFloat()
            },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = when (val phase = state.phase) {
                ImportPhase.Structure ->
                    "${phase.label()}: ${state.chaptersDone} of ${state.totalChapters} files"
                null ->
                    "Chapter ${state.chaptersDone} of ${state.totalChapters}: ${state.chapterTitle}"
                else ->
                    "${phase.label()}: chapter ${state.chaptersDone} of ${state.totalChapters}: " +
                        state.chapterTitle
            },
            style = MaterialTheme.typography.bodyMedium
        )
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
            text = state.phase?.let { "${it.label()}…" } ?: "Starting…",
            style = MaterialTheme.typography.bodyMedium
        )
    }
    ImportSilenceLine(state)
    Spacer(Modifier.height(16.dp))
    OutlinedButton(onClick = onCancel) { Text("Cancel") }
}

/**
 * OPEN4: the progress line freezes without a word when the pipeline sits
 * inside one long step (one big PDF page range on the Tab E). This line
 * counts the silence, so a frozen bar names how long and which step; it
 * appears only after 10 quiet seconds and resets on every progress event.
 */
@Composable
private fun ImportSilenceLine(state: ImportUiState.Importing) {
    var secs by remember(state.lastEventAtMs) { mutableIntStateOf(0) }
    LaunchedEffect(state.lastEventAtMs) {
        while (true) {
            delay(1_000L)
            secs++
        }
    }
    if (secs < 10) return
    val last = state.chapterTitle.ifBlank { state.phase?.label() ?: "starting up" }
    Text(
        text = "No progress for ${secs} s. Still working on: $last",
        style = MaterialTheme.typography.bodySmall
    )
}

/** RD7a: thousands separators, fixed to Locale.US so the output does not vary by device language. */
fun formatWordCount(words: Int): String = NumberFormat.getIntegerInstance(Locale.US).format(words)

@Composable
private fun SucceededContent(
    state: ImportUiState.Succeeded,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val report = state.report
    Column(modifier.fillMaxSize()) {
        AuloudTopAppBar(title = "Book added")
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = report.title,
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center
                )
                report.author?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "${report.chapters} chapters, ${formatWordCount(report.words)} words",
                    style = MaterialTheme.typography.bodyMedium
                )
                // Device feedback: Done sits above the (often long) lists so no scroll is needed.
                Spacer(Modifier.height(24.dp))
                Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text("Done")
                }
                if (report.drops.isNotEmpty()) {
                    ExpandableList("Removed while cleaning (${report.drops.size})", report.drops)
                }
                if (report.warnings.isNotEmpty()) {
                    ExpandableList("Notes (${report.warnings.size})", report.warnings)
                }
            }
        }
    }
}

@Composable
private fun ExpandableList(label: String, items: List<String>) {
    var open by remember { mutableStateOf(false) }
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clickable { open = !open },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        AuloudIcon(if (open) R.drawable.ic_expand_less else R.drawable.ic_expand_more, null)
    }
    if (open) CappedList(items)
}

// The result column is eager (one scroll column); 800+ warnings composed at once froze Main for ~10 s.
private const val MAX_LISTED = MAX_LISTED_ON_SCREEN

/** User-facing label for an import pass; the pipeline only reports the typed phase. */
private fun ImportPhase.label(): String = when (this) {
    ImportPhase.Structure -> "Reading book structure"
    ImportPhase.Preparing -> "Preparing"
    ImportPhase.Saving -> "Saving"
    ImportPhase.Checking -> "Checking"
}

/** First [MAX_LISTED] lines plus a "... and N more" line; the rest are logged by [ImportViewModel]. */
@Composable
private fun CappedList(
    items: List<String>,
    color: Color = Color.Unspecified
) {
    items.take(MAX_LISTED).forEach { item ->
        Text(text = item, style = MaterialTheme.typography.bodySmall, color = color)
    }
    if (items.size > MAX_LISTED) {
        Text(
            text = "... and ${items.size - MAX_LISTED} more",
            style = MaterialTheme.typography.bodySmall,
            color = color
        )
    }
}

@Composable
private fun FailedContent(state: ImportUiState.Failed, onDismiss: () -> Unit, modifier: Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Could not add this book",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(text = state.headline, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        if (state.details.isNotEmpty()) {
            Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()) {
                ExpandableList("Details (${state.details.size})", state.details)
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(onClick = onDismiss) { Text("Close") }
    }
}

private val previewState = ImportUiState.Succeeded(
    ImportReport(
        bookId = "b", bundleDir = "d", title = "Pride and Prejudice", author = "Jane Austen",
        chapters = 61, words = 122_189,
        drops = listOf("toc.xhtml: contents page"), warnings = listOf("Chapter 3: no dialogue found"),
        elapsedMs = 1000
    )
)

@Preview(widthDp = 800, heightDp = 600)
@Composable
private fun ImportSucceededLight() = AuloudTheme(ThemeMode.Light) {
    Surface(Modifier.fillMaxSize()) { ImportScreen(previewState, {}, {}) }
}

@Preview(widthDp = 800, heightDp = 600, fontScale = 1.3f)
@Composable
private fun ImportSucceededLargeText() = AuloudTheme(ThemeMode.Light) {
    Surface(Modifier.fillMaxSize()) { ImportScreen(previewState, {}, {}) }
}

@Preview(widthDp = 800, heightDp = 600)
@Composable
private fun ImportSucceededDark() = AuloudTheme(ThemeMode.Dark) {
    Surface(Modifier.fillMaxSize()) { ImportScreen(previewState, {}, {}) }
}
