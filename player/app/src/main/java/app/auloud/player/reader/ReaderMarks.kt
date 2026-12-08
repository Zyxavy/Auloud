package app.auloud.player.reader

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.auloud.player.bundle.Sentence
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.ReaderMark
import app.auloud.player.data.ReaderMarkDao
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ReaderMarks(
    private val bookId: String,
    private val dao: ReaderMarkDao,
    private val scope: CoroutineScope
) {
    val saved = dao.observe(bookId)
    var showing by mutableStateOf(false)
    var pendingOpen by mutableStateOf<ReaderMark?>(null)
    var message by mutableStateOf<String?>(null)
    var selection by mutableStateOf<Selection?>(null)
        private set

    sealed interface Selection {
        data object HighlightStart : Selection
        data class HighlightEnd(val chapterIndex: Int, val start: MarkPoint) : Selection
    }

    fun begin(selection: Selection) {
        this.selection = selection
        showing = false
        message = null
    }

    fun cancelSelection() {
        selection = null
    }

    fun saveSentence(chapterIndex: Int, sentences: List<Sentence>, sentence: Sentence, highlight: Boolean) {
        showing = false
        val point = MarkPoint(sentence.sid, 0, sentence.text.length)
        save(chapterIndex, sentences, point, point, highlight)
    }

    fun pick(chapterIndex: Int, sentences: List<Sentence>, point: MarkPoint) {
        when (val active = selection) {
            Selection.HighlightStart -> selection = Selection.HighlightEnd(chapterIndex, point)
            is Selection.HighlightEnd -> {
                if (active.chapterIndex == chapterIndex) {
                    save(chapterIndex, sentences, active.start, point, highlight = true)
                } else {
                    selection = Selection.HighlightStart
                    message = "Choose both ends of a highlight in the same chapter."
                }
            }
            null -> Unit
        }
    }

    fun remove(mark: ReaderMark) {
        scope.launch {
            try {
                dao.remove(bookId, mark.id)
            } catch (_: SQLiteException) {
                message = "The mark could not be removed."
            }
        }
    }

    private fun save(chapterIndex: Int, sentences: List<Sentence>, from: MarkPoint, to: MarkPoint, highlight: Boolean) {
        selection = null
        scope.launch {
            val mark = withContext(Dispatchers.Default) {
                createReaderMark(bookId, chapterIndex, sentences, from, to, highlight)
            }
            if (mark == null) {
                message = "Choose text to save a mark."
                return@launch
            }
            try {
                dao.add(mark)
                message = if (highlight) "Highlight saved" else "Bookmark saved"
            } catch (_: SQLiteException) {
                message = "The mark could not be saved."
            }
        }
    }
}

@Composable
internal fun rememberReaderMarks(bookId: String): ReaderMarks {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    return remember(context, bookId, scope) {
        ReaderMarks(bookId, AuloudDatabase.open(context).readerMarkDao(), scope)
    }
}

@Composable
internal fun ReaderMarksBar(editor: ReaderMarks, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val selection = editor.selection
        if (selection == null) {
            TextButton(onClick = { editor.showing = true }) { Text("Saved marks") }
        } else {
            Text(
                text = when (selection) {
                    ReaderMarks.Selection.HighlightStart -> "Tap where the highlight starts"
                    is ReaderMarks.Selection.HighlightEnd -> "Tap where the highlight ends"
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium
            )
            TextButton(onClick = editor::cancelSelection) { Text("Cancel") }
        }
    }
}

@Composable
internal fun ReaderMarksDialog(
    editor: ReaderMarks,
    saved: List<ReaderMark>,
    saveCurrent: ((Boolean) -> Unit)?,
    onOpen: (ReaderMark) -> Unit
) {
    AlertDialog(
        onDismissRequest = { editor.showing = false },
        title = { Text("Saved marks") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = saveCurrent != null, onClick = { saveCurrent?.invoke(false) }) {
                    Text("Bookmark current sentence")
                }
                TextButton(enabled = saveCurrent != null, onClick = { saveCurrent?.invoke(true) }) {
                    Text("Highlight current sentence")
                }
                TextButton(onClick = { editor.begin(ReaderMarks.Selection.HighlightStart) }) { Text("Highlight text") }
                if (saved.isEmpty()) Text("No saved marks")
                LazyColumn(Modifier.heightIn(max = 250.dp)) {
                    items(saved, key = { it.id }) { mark ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { onOpen(mark) }, modifier = Modifier.weight(1f)) {
                                Column(Modifier.fillMaxWidth()) {
                                    val label = if (mark.highlight) "Highlight" else "Bookmark"
                                    Text("$label · Chapter ${mark.chapterIndex + 1}", style = MaterialTheme.typography.labelMedium)
                                    Text(mark.preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            TextButton(onClick = { editor.remove(mark) }) { Text("Remove") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { editor.showing = false }) { Text("Done") } }
    )
}
