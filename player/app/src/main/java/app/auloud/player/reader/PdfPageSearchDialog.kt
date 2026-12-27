package app.auloud.player.reader

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun PdfPageSearchDialog(
    source: OriginalPdfSource,
    count: Int,
    startPage: Int,
    onJump: (Int, PdfSelection, IntRange) -> Unit,
    onPlay: (suspend (Int, PdfPassage) -> Boolean)?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val latestJump by rememberUpdatedState(onJump)
    val latestPlay by rememberUpdatedState(onPlay)
    val latestDismiss by rememberUpdatedState(onDismiss)

    val controller = remember(source) {
        PdfPageSearchController(
            source = source,
            initialPageCount = count,
            startPage = startPage,
            backend = AndroidPdfPageSearchBackend(context)
        )
    }
    val state by controller.state.collectAsState()
    var query by rememberSaveable(pdfSearchSourceKey(source)) { mutableStateOf("") }
    var searchJob by remember(controller) { mutableStateOf<Job?>(null) }
    var actionJob by remember(controller) { mutableStateOf<Job?>(null) }
    var busyAction by remember(controller) { mutableStateOf<Pair<String, Boolean>?>(null) }
    var actionError by remember(controller) { mutableStateOf<String?>(null) }

    fun launchSearch(term: String, debounceMs: Long) {
        searchJob?.cancel()
        actionError = null
        searchJob = scope.launch {
            if (debounceMs > 0L && term.isNotBlank()) delay(debounceMs)
            controller.search(term)
        }
    }

    LaunchedEffect(controller) {
        if (query.isNotBlank() && controller.state.value.status == PdfPageSearchStatus.IDLE) {
            launchSearch(query, debounceMs = 0L)
        }
    }

    DisposableEffect(controller) {
        onDispose {
            searchJob?.cancel()
            actionJob?.cancel()
            CoroutineScope(Dispatchers.IO).launch { controller.close() }
        }
    }

    fun jumpToHit(hit: PdfPageSearchHit) {
        if (busyAction != null) return
        val token = pdfSearchHitKey(hit) to false
        busyAction = token
        actionError = null
        actionJob = scope.launch {
            try {
                searchJob?.cancelAndJoin()
                when (val verified = controller.verifyHit(hit)) {
                    is PdfSearchVerification.Verified -> {
                        latestJump(verified.page, verified.selection, verified.matchRange)
                        latestDismiss()
                    }
                    is PdfSearchVerification.Stale -> actionError = verified.reason
                    is PdfSearchVerification.PermissionDenied -> actionError = verified.reason
                    is PdfSearchVerification.Failed -> actionError = verified.reason
                }
            } finally {
                if (busyAction == token) busyAction = null
            }
        }
    }

    fun playFromHit(hit: PdfPageSearchHit) {
        val playCallback = latestPlay ?: return
        if (busyAction != null) return
        val token = pdfSearchHitKey(hit) to true
        busyAction = token
        actionError = null
        actionJob = scope.launch {
            try {
                searchJob?.cancelAndJoin()
                when (val verified = controller.verifyHit(hit)) {
                    is PdfSearchVerification.Verified -> {
                        val passage = verified.passage
                        if (passage == null) {
                            actionError = "Reading order on page ${verified.page} is uncertain. Use Go to page instead."
                        } else {
                            val started = try {
                                playCallback(verified.page, passage)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                false
                            }
                            if (started) {
                                latestDismiss()
                            } else {
                                actionError = "Could not start playback from page ${verified.page}. You can still go to the page."
                            }
                        }
                    }
                    is PdfSearchVerification.Stale -> actionError = verified.reason
                    is PdfSearchVerification.PermissionDenied -> actionError = verified.reason
                    is PdfSearchVerification.Failed -> actionError = verified.reason
                }
            } finally {
                if (busyAction == token) busyAction = null
            }
        }
    }

    AlertDialog(
        onDismissRequest = latestDismiss,
        title = { Text("Search PDF") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { next ->
                        val capped = next.take(MAX_PDF_SEARCH_QUERY_CHARS)
                        query = capped
                        launchSearch(capped, debounceMs = 250L)
                    },
                    label = { Text("Word or phrase") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        focusManager.clearFocus()
                        launchSearch(query, debounceMs = 0L)
                    }),
                    modifier = Modifier.fillMaxWidth()
                )

                when (state.status) {
                    PdfPageSearchStatus.PREPARING -> {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Preparing PDF for search" }
                        )
                    }
                    PdfPageSearchStatus.SEARCHING, PdfPageSearchStatus.PAUSED -> {
                        if (state.totalPages > 0) {
                            LinearProgressIndicator(
                                progress = { state.progressFraction },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics {
                                        contentDescription = "Search progress: ${state.scannedPages} of ${state.totalPages} pages"
                                    }
                            )
                        } else if (state.status == PdfPageSearchStatus.SEARCHING) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    else -> Unit
                }

                pdfSearchStatusText(state)?.let { status ->
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (state.status == PdfPageSearchStatus.FAILED ||
                            state.status == PdfPageSearchStatus.PERMISSION_DENIED
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }

                if (state.isActive || state.canResume || state.canRetry || query.isNotEmpty()) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (state.isActive) {
                            TextButton(
                                onClick = { searchJob?.cancel() },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Cancel") }
                        }
                        if (state.canResume) {
                            TextButton(
                                onClick = {
                                    searchJob?.cancel()
                                    actionError = null
                                    searchJob = scope.launch { controller.resume() }
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Resume") }
                        }
                        if (state.canRetry) {
                            TextButton(
                                onClick = {
                                    searchJob?.cancel()
                                    actionError = null
                                    searchJob = scope.launch { controller.retry() }
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Retry") }
                        }
                        if (query.isNotEmpty()) {
                            TextButton(
                                onClick = {
                                    query = ""
                                    launchSearch("", debounceMs = 0L)
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Clear") }
                        }
                    }
                }

                actionError?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }

                if (state.hits.isNotEmpty()) {
                    val highlightBg = MaterialTheme.colorScheme.secondaryContainer
                    val highlightFg = MaterialTheme.colorScheme.onSecondaryContainer
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                    ) {
                        items(state.hits, key = ::pdfSearchHitKey) { hit ->
                            val key = pdfSearchHitKey(hit)
                            val openingJump = busyAction == (key to false)
                            val startingPlay = busyAction == (key to true)
                            val anyBusy = busyAction != null
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "Page ${hit.page}",
                                    style = MaterialTheme.typography.labelLarge
                                )
                                Text(
                                    text = buildAnnotatedString {
                                        append(hit.snippet)
                                        val range = hit.snippetMatchRange
                                        if (!range.isEmpty() &&
                                            range.first in hit.snippet.indices &&
                                            range.last in range.first..hit.snippet.lastIndex
                                        ) {
                                            addStyle(
                                                SpanStyle(
                                                    fontWeight = FontWeight.Bold,
                                                    background = highlightBg,
                                                    color = highlightFg
                                                ),
                                                start = range.first,
                                                end = range.last + 1
                                            )
                                        }
                                    },
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    TextButton(
                                        enabled = !anyBusy,
                                        onClick = { jumpToHit(hit) },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .semantics { contentDescription = "Go to page ${hit.page}" }
                                    ) {
                                        Text(if (openingJump) "Opening..." else "Go to page")
                                    }
                                    if (latestPlay != null) {
                                        if (hit.uncertainOrder) {
                                            Text(
                                                text = "Reading order uncertain",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else {
                                            TextButton(
                                                enabled = !anyBusy,
                                                onClick = { playFromHit(hit) },
                                                modifier = Modifier
                                                    .heightIn(min = 48.dp)
                                                    .semantics { contentDescription = "Play from page ${hit.page}" }
                                            ) {
                                                Text(if (startingPlay) "Starting..." else "Play")
                                            }
                                        }
                                    }
                                }
                                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = latestDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Close") }
        }
    )
}

internal fun pdfSearchHitKey(hit: PdfPageSearchHit): String =
    "${hit.page}:${hit.matchRange.first}:${hit.matchRange.last}"

internal fun pdfSearchStatusText(state: PdfPageSearchState): String? = when (state.status) {
    PdfPageSearchStatus.IDLE -> {
        if (state.indexedPages > 0 && state.totalPages > 0) {
            "${state.indexedPages} of ${state.totalPages} ${pageWord(state.totalPages)} indexed. Enter text to search."
        } else {
            null
        }
    }
    PdfPageSearchStatus.PREPARING -> "Preparing PDF for search..."
    PdfPageSearchStatus.SEARCHING -> {
        val hitPart = if (state.hits.isEmpty()) "" else " (${matchCountText(state.hits.size)} so far)"
        if (state.totalPages > 0) {
            val active = state.currentPage ?: (state.scannedPages + 1).coerceAtMost(state.totalPages)
            "Searching page $active of ${state.totalPages} (${state.scannedPages} of ${state.totalPages} searched)$hitPart."
        } else {
            "Searching PDF..."
        }
    }
    PdfPageSearchStatus.PAUSED -> {
        if (state.totalPages <= 0) {
            "Search paused before opening the PDF. Resume to continue."
        } else if (state.hits.isNotEmpty()) {
            "Paused after ${state.scannedPages} of ${state.totalPages} ${pageWord(state.totalPages)}. " +
                "${matchCountText(state.hits.size)} found so far. Resume to search the rest."
        } else {
            "Paused after ${state.scannedPages} of ${state.totalPages} ${pageWord(state.totalPages)}. " +
                "Incomplete results, no matches found yet. Resume to search the rest."
        }
    }
    PdfPageSearchStatus.COMPLETED -> when {
        state.limited -> {
            "Showing first ${state.hits.size} matches after ${state.scannedPages} of ${state.totalPages} " +
                "${pageWord(state.totalPages)}. Narrow your search for more."
        }
        state.hits.isNotEmpty() && state.failedPages > 0 -> {
            "${matchCountText(state.hits.size)}. Partial results: could not search " +
                "${state.failedPages} ${pageWord(state.failedPages)}."
        }
        state.hits.isNotEmpty() -> {
            "${matchCountText(state.hits.size)} in ${state.totalPages} ${pageWord(state.totalPages)}."
        }
        state.failedPages > 0 && state.totalPages > 0 && state.failedPages >= state.totalPages -> {
            "Could not search any of the ${state.totalPages} ${pageWord(state.totalPages)}."
        }
        state.failedPages > 0 && !state.hasSearchableText -> {
            "Partial search: could not search ${state.failedPages} ${pageWord(state.failedPages)}, " +
                "and no searchable text was found in other pages."
        }
        state.failedPages > 0 -> {
            "No matches in searched pages. Partial search: could not search " +
                "${state.failedPages} ${pageWord(state.failedPages)}."
        }
        !state.hasSearchableText -> "This PDF has no searchable text."
        else -> "No matches in ${state.totalPages} ${pageWord(state.totalPages)}."
    }
    PdfPageSearchStatus.PERMISSION_DENIED -> {
        state.errorMessage
            ?: "Text search is unavailable because this PDF restricts text extraction or access was lost."
    }
    PdfPageSearchStatus.FAILED -> {
        state.errorMessage ?: "Cannot search this PDF. It may be damaged, too large, or unavailable."
    }
}

private fun pageWord(count: Int): String = if (count == 1) "page" else "pages"

private fun matchCountText(count: Int): String = if (count == 1) "1 match" else "$count matches"
