package app.auloud.player.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.auloud.player.library.BookUiModel
import app.auloud.player.playback.PlaybackIntents
import app.auloud.player.storage.BundleStorage
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.delay

@Composable
internal fun FindInBookAction(
    book: BookUiModel, storage: BundleStorage, onPlay: (Int, Boolean) -> Unit = { _, _ -> }
) {
    var open by rememberSaveable(book.id) { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(Icons.Default.Search, contentDescription = "Find in book")
    }
    if (open) FindInBookDialog(book, storage, onClose = { open = false }, onPlay = onPlay)
}

@Composable
internal fun FindInBookDialog(
    book: BookUiModel,
    storage: BundleStorage,
    onClose: () -> Unit,
    onPlay: (Int, Boolean) -> Unit = { _, _ -> }
) {
    val search = remember(storage, book.bundleDir) { BookSearch(storage, book.bundleDir) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<BookSearchResults?>(null) }
    var failed by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<BookSearchHit?>(null) }
    var attempt by remember { mutableStateOf(0) }

    LaunchedEffect(search, query, attempt) {
        if (query.isNotBlank()) {
            delay(250L)
            results = search.find(query)
            failed = results == null
        }
    }

    val hit = selected
    if (hit != null) {
        PassageDialog(book.id, search, hit, query, onBack = { selected = null }) { rendered ->
            onClose()
            onPlay(hit.chapterIndex, rendered)
        }
        return
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Find in book") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        query = it.take(200)
                        results = null
                        failed = false
                    },
                    label = { Text("Word or phrase") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                val ready = results
                val status = when {
                    query.isBlank() -> null
                    failed -> "Could not open the book. Check that its folder is available."
                    ready == null -> "Searching…"
                    !ready.hasText && ready.skipped > 0 -> "Could not read searchable text."
                    !ready.hasText -> "This book has no searchable text."
                    ready.hits.isEmpty() -> "No matches."
                    ready.limited -> "First ${ready.hits.size} matches. Narrow your search for more."
                    else -> "${ready.hits.size} ${if (ready.hits.size == 1) "match" else "matches"}."
                }
                if (status != null) Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (ready != null && ready.skipped > 0) {
                    Text("Could not read ${ready.skipped} ${if (ready.skipped == 1) "chapter" else "chapters"}.")
                }
                if (failed || (ready?.skipped ?: 0) > 0) {
                    TextButton(onClick = { results = null; failed = false; attempt++ }) { Text("Retry") }
                }
                if (ready != null && ready.hits.isNotEmpty()) {
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(ready.hits, key = { "${it.chapterIndex}:${it.sid}" }) { item ->
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable(role = Role.Button) { selected = item }
                                    .padding(vertical = 12.dp)
                            ) {
                                Text(item.chapterTitle, style = MaterialTheme.typography.labelLarge)
                                Text(item.excerpt, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } }
    )
}

@Composable
private fun PassageDialog(
    bookId: String,
    search: BookSearch,
    hit: BookSearchHit,
    query: String,
    onBack: () -> Unit,
    onPlay: (Boolean) -> Unit
) {
    val appContext = LocalContext.current.applicationContext
    var passage by remember(hit) { mutableStateOf<BookSearchPassage?>(null) }
    var loading by remember(hit) { mutableStateOf(true) }
    var playbackFailed by remember(hit) { mutableStateOf(false) }
    LaunchedEffect(search, hit, query) {
        passage = search.passage(hit, query)
        loading = false
    }
    AlertDialog(
        onDismissRequest = onBack,
        title = { Text(hit.chapterTitle) },
        text = {
            val context = passage
            if (context == null) {
                Text(if (loading) "Opening passage…" else "This passage is unavailable. Search again.")
            } else {
                LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(context.before) { Text(it) }
                    item { Text(context.match, fontWeight = FontWeight.SemiBold) }
                    items(context.after) { Text(it) }
                    if (playbackFailed) item { Text("Could not start playback. Try again.") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onBack) { Text("Back to results") } },
        confirmButton = {
            TextButton(
                enabled = passage != null,
                onClick = {
                    val context = passage ?: return@TextButton
                    try {
                        appContext.startService(
                            PlaybackIntents.playSentence(appContext, bookId, hit.chapterIndex, hit.sid, context.startMs)
                        )
                        onPlay(context.startMs != null)
                    } catch (_: IllegalStateException) {
                        playbackFailed = true
                    } catch (_: SecurityException) {
                        playbackFailed = true
                    }
                }
            ) { Text("Play from here") }
        }
    )
}
