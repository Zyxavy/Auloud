package app.auloud.player.reader

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.ChapterText
import app.auloud.player.library.BookUiModel
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.RecordedWordCache
import app.auloud.player.storage.RecordedWords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class RecordedTimings(val cache: RecordedWordCache?) {
    var words by mutableStateOf<RecordedWords?>(null)
    var busy by mutableStateOf(cache != null)
    var message by mutableStateOf<String?>(null)
    var pick: () -> Unit = {}

    suspend fun verify(importing: Boolean, read: () -> RecordedWords?) {
        busy = true
        message = null
        try {
            words = withContext(Dispatchers.IO) { read() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message = if (importing) "Could not import timings. Choose the matching file for this chapter."
                else "Saved timings no longer match. Import a new file for this chapter."
        } finally {
            busy = false
        }
    }

    @Composable
    fun Controls() {
        if (cache == null) return
        Text(when {
            busy -> "Checking word timings…"
            words != null -> "Word highlighting is on for this chapter."
            else -> "Import a Scribe timing file to highlight recorded words in this chapter."
        })
        message?.let { Text(it) }
        TextButton(onClick = pick, enabled = !busy) { Text("Import word timings") }
    }
}

@Composable
internal fun rememberRecordedTimings(
    book: BookUiModel,
    storage: BundleStorage,
    info: ChapterInfo?,
    chapter: ChapterText?
): RecordedTimings {
    val app = LocalContext.current.applicationContext
    val state = remember(book.id, storage, info, chapter) {
        RecordedTimings(
            if (chapter != null && info != null && info.audio.isNotBlank() && info.index == chapter.chapter) {
                RecordedWordCache(app.cacheDir, book.id, storage, book.bundleDir, info, chapter)
            } else null
        )
    }
    LaunchedEffect(state) {
        state.cache?.let { cache -> state.verify(false) { cache.load() } }
    }
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val cache = state.cache
        if (uri != null && cache != null) {
            scope.launch {
                state.verify(true) {
                    requireNotNull(app.contentResolver.openInputStream(uri)).use(cache::install)
                }
            }
        }
    }
    state.pick = { picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
    return state
}
