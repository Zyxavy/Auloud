package app.auloud.player.reader

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.auloud.player.ui.AuloudTopAppBar
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.auloud.player.ui.Button
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Migrates saved original-PDF marks from [fromId] to [toId] after a verified preview handoff.
 * Merges into any existing marks under [toId] without overwriting and clears [fromId] atomically.
 */
internal fun migratePdfMarks(context: Context, fromId: String, toId: String) {
    val appContext = context.applicationContext ?: context
    val prefs = appContext.getSharedPreferences(PDF_MARKS_PREFS, Context.MODE_PRIVATE)
    PdfMarksStore(prefs).migrate(fromId, toId)
}

@Composable
internal fun rememberPdfMarks(source: OriginalPdfSource): PdfMarks {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences(PDF_MARKS_PREFS, Context.MODE_PRIVATE) }
    val state = remember(context, source, prefs) {
        PdfMarks(
            sourceId = source.viewportId,
            store = PdfMarksStore(prefs),
            extractPage = { page ->
                withContext(Dispatchers.IO) {
                    PdfSelection(extractPdfGlyphs(context, source, page))
                }
            }
        )
    }
    DisposableEffect(prefs, source.viewportId, state) {
        val expectedKey = source.viewportId?.takeIf { it.isNotBlank() }?.let(::pdfMarksStorageKey)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
            if (expectedKey != null && (changedKey == null || changedKey == expectedKey)) {
                state.reload()
            }
        }
        if (expectedKey != null) prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            if (expectedKey != null) prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    return state
}

internal class PdfMarks internal constructor(
    private val sourceId: String?,
    private val store: PdfMarksStore,
    private val extractPage: suspend (Int) -> PdfSelection,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var marks by mutableStateOf(store.load(sourceId))
    private var showingList by mutableStateOf(false)
    private var editor by mutableStateOf<PdfMarkDraft?>(null)
    private var notice by mutableStateOf<String?>(null)
    private val pageCache = PdfMarkPageCache(MAX_PDF_MARK_PAGE_CACHE)
    private var cacheRevision by mutableIntStateOf(0)
    private val resolutions = mutableStateMapOf<String, PdfMarkResolution>()
    private var restricted by mutableStateOf(false)

    fun addSelection(page: Int, selection: PdfSelection, range: IntRange) {
        val anchor = if (page >= 1) createPdfHighlightAnchor(selection, range) else null
        if (anchor == null) {
            notice = "Select readable text on the page to save a highlight."
            return
        }
        notice = null
        showingList = false
        editor = PdfMarkDraft.NewHighlight(page = page, selection = selection, anchor = anchor)
    }

    fun bookmark(page: Int) {
        if (page < 1) return
        notice = null
        showingList = false
        val existing = marks.firstOrNull { it.kind == PdfMarkKind.BOOKMARK && it.page == page }
        editor = if (existing != null) {
            PdfMarkDraft.EditExisting(existing)
        } else {
            PdfMarkDraft.NewBookmark(page = page)
        }
    }

    fun show() {
        notice = null
        editor = null
        showingList = true
    }

    internal fun reload() {
        val loaded = store.load(sourceId)
        if (loaded == marks) return
        marks = loaded
        val validIds = loaded.mapTo(HashSet(loaded.size)) { it.id }
        val stale = resolutions.keys.filter { it !in validIds }
        for (id in stale) resolutions.remove(id)
        if (restricted) {
            for (mark in loaded) {
                if (mark.kind == PdfMarkKind.HIGHLIGHT) resolutions[mark.id] = PdfMarkResolution.RESTRICTED
            }
        } else {
            for (page in pageCache.cachedPages()) {
                resolutions.putAll(evaluatePageResolutions(page, loaded, pageCache))
            }
        }
        cacheRevision++
    }

    @Composable
    fun visible(pages: List<Int>): Map<Int, List<PdfMarkPaint>> {
        val activePages = remember(pages) {
            pages.asSequence().filter { it >= 1 }.distinct().take(MAX_PDF_MARK_VISIBLE_PAGES).toList()
        }
        val currentMarks = marks
        val revision = cacheRevision
        val isRestricted = restricted
        val nextPage = remember(activePages, currentMarks, revision, isRestricted) {
            pagesNeedingMarkExtraction(activePages, currentMarks, pageCache).firstOrNull()
        }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle, nextPage, isRestricted) {
            val page = nextPage ?: return@LaunchedEffect
            if (isRestricted || pageCache.restricted || pageCache.contains(page)) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (pageCache.restricted || pageCache.contains(page)) return@repeatOnLifecycle
                loadPdfMarkPage(pageCache, page, extractPage)
                syncPageResolution(page)
            }
        }
        return remember(activePages, currentMarks, revision, isRestricted) {
            resolvePdfMarkPaints(activePages, currentMarks, pageCache)
        }
    }

    @Composable
    fun Dialogs(source: OriginalPdfSource, count: Int, onJump: (Int) -> Unit) {
        notice?.let { message ->
            AlertDialog(
                onDismissRequest = { notice = null },
                title = { Text("Cannot save highlight") },
                text = { Text(message) },
                confirmButton = { TextButton(onClick = { notice = null }) { Text("Close") } }
            )
            return
        }

        editor?.let { draft ->
            PdfMarkEditorDialog(
                draft = draft,
                resolution = (draft as? PdfMarkDraft.EditExisting)?.mark?.id?.let { resolutions[it] },
                onColorChange = ::updateDraftColor,
                onNoteChange = ::updateDraftNote,
                onSave = ::saveDraft,
                onRemove = if (draft is PdfMarkDraft.EditExisting) {
                    {
                        removeMark(draft.mark.id)
                        editor = null
                    }
                } else null,
                onDismiss = { editor = null }
            )
            return
        }

        if (showingList) {
            PdfMarksListDialog(
                source = source, count = count,
                marks = marks,
                resolutions = resolutions,
                restricted = restricted,
                onJump = { page ->
                    showingList = false
                    onJump(page)
                },
                onEdit = { mark ->
                    showingList = false
                    editor = PdfMarkDraft.EditExisting(mark)
                },
                onRemove = ::removeMark,
                onDismiss = { showingList = false }
            )
        }
    }

    private fun syncPageResolution(page: Int) {
        if (pageCache.restricted) {
            restricted = true
            for (mark in marks) {
                if (mark.kind == PdfMarkKind.HIGHLIGHT) resolutions[mark.id] = PdfMarkResolution.RESTRICTED
            }
        } else {
            resolutions.putAll(evaluatePageResolutions(page, marks, pageCache))
        }
        cacheRevision++
    }

    private fun updateDraftColor(color: PdfMarkColor) {
        editor = when (val current = editor) {
            is PdfMarkDraft.NewHighlight -> current.copy(color = color, error = null)
            is PdfMarkDraft.EditExisting -> current.copy(color = color, error = null)
            else -> current
        }
    }

    private fun updateDraftNote(note: String) {
        val bounded = note.take(MAX_PDF_MARK_NOTE_LENGTH)
        editor = when (val current = editor) {
            is PdfMarkDraft.NewHighlight -> current.copy(note = bounded, error = null)
            is PdfMarkDraft.NewBookmark -> current.copy(note = bounded, error = null)
            is PdfMarkDraft.EditExisting -> current.copy(note = bounded, error = null)
            null -> null
        }
    }

    private fun saveDraft() {
        val current = editor ?: return
        val now = clock()
        when (current) {
            is PdfMarkDraft.NewHighlight -> {
                if (marks.size >= MAX_PDF_MARKS_PER_BOOK) {
                    editor = current.copy(error = limitMessage())
                    return
                }
                val created = newPdfHighlight(
                    page = current.page,
                    anchor = current.anchor,
                    color = current.color,
                    note = current.note,
                    now = now
                ) ?: return
                val updated = sortPdfMarks(marks + created)
                marks = updated
                store.save(sourceId, updated)
                if (!pageCache.restricted) {
                    pageCache.putSelection(current.page, current.selection)
                    resolutions.putAll(evaluatePageResolutions(current.page, updated, pageCache))
                    cacheRevision++
                }
                editor = null
            }

            is PdfMarkDraft.NewBookmark -> {
                if (marks.size >= MAX_PDF_MARKS_PER_BOOK) {
                    editor = current.copy(error = limitMessage())
                    return
                }
                val created = newPdfBookmark(page = current.page, note = current.note, now = now) ?: return
                val updated = sortPdfMarks(marks + created)
                marks = updated
                store.save(sourceId, updated)
                editor = null
            }

            is PdfMarkDraft.EditExisting -> {
                val edited = current.mark.copy(
                    color = if (current.mark.kind == PdfMarkKind.HIGHLIGHT) current.color else current.mark.color,
                    note = sanitizePdfMarkNote(current.note),
                    updatedAt = now
                )
                val updated = sortPdfMarks(marks.map { if (it.id == edited.id) edited else it })
                marks = updated
                store.save(sourceId, updated)
                cacheRevision++
                editor = null
            }
        }
    }

    private fun removeMark(id: String) {
        val updated = marks.filterNot { it.id == id }
        if (updated.size == marks.size) return
        marks = updated
        resolutions.remove(id)
        store.save(sourceId, updated)
        cacheRevision++
    }

    private fun limitMessage(): String =
        "You can save up to $MAX_PDF_MARKS_PER_BOOK marks per PDF. Remove an older mark first."
}

private sealed interface PdfMarkDraft {
    val page: Int
    val note: String
    val error: String?

    data class NewHighlight(
        override val page: Int,
        val selection: PdfSelection,
        val anchor: PdfMarkAnchor,
        val color: PdfMarkColor = PdfMarkColor.YELLOW,
        override val note: String = "",
        override val error: String? = null
    ) : PdfMarkDraft

    data class NewBookmark(
        override val page: Int,
        override val note: String = "",
        override val error: String? = null
    ) : PdfMarkDraft

    data class EditExisting(
        val mark: PdfMark,
        val color: PdfMarkColor = mark.color,
        override val note: String = mark.note,
        override val error: String? = null
    ) : PdfMarkDraft {
        override val page: Int get() = mark.page
    }
}

@Composable
private fun PdfMarkEditorDialog(
    draft: PdfMarkDraft,
    resolution: PdfMarkResolution?,
    onColorChange: (PdfMarkColor) -> Unit,
    onNoteChange: (String) -> Unit,
    onSave: () -> Unit,
    onRemove: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    val isHighlight = draft is PdfMarkDraft.NewHighlight ||
        (draft is PdfMarkDraft.EditExisting && draft.mark.kind == PdfMarkKind.HIGHLIGHT)
    val selectedColor = when (draft) {
        is PdfMarkDraft.NewHighlight -> draft.color
        is PdfMarkDraft.EditExisting -> draft.color
        is PdfMarkDraft.NewBookmark -> PdfMarkColor.YELLOW
    }
    val quote = when (draft) {
        is PdfMarkDraft.NewHighlight -> draft.anchor.quote
        is PdfMarkDraft.EditExisting -> draft.mark.anchor?.quote.orEmpty()
        is PdfMarkDraft.NewBookmark -> ""
    }
    val title = when (draft) {
        is PdfMarkDraft.NewHighlight -> "Save highlight"
        is PdfMarkDraft.NewBookmark -> "Bookmark page ${draft.page}"
        is PdfMarkDraft.EditExisting ->
            if (draft.mark.kind == PdfMarkKind.HIGHLIGHT) "Edit highlight" else "Edit bookmark"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Page ${draft.page}", style = MaterialTheme.typography.labelLarge)
                if (isHighlight && quote.isNotBlank()) {
                    Text(
                        text = quote,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (isHighlight) {
                    resolutionMessage(resolution)?.let { warning ->
                        Text(
                            text = warning,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text("Highlight color", style = MaterialTheme.typography.labelLarge)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (option in PdfMarkColor.entries) {
                            ColorOptionChip(
                                color = option,
                                selected = option == selectedColor,
                                onClick = { onColorChange(option) }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = draft.note,
                    onValueChange = onNoteChange,
                    label = { Text("Note (optional)") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                draft.error?.let { message ->
                    Text(
                        text = message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onSave) { Text("Save") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onRemove != null) {
                    TextButton(onClick = onRemove) { Text("Remove") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

@Composable
private fun ColorOptionChip(
    color: PdfMarkColor,
    selected: Boolean,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) scheme.primaryContainer else Color.Transparent,
        contentColor = if (selected) scheme.onPrimaryContainer else scheme.onSurface,
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) scheme.primary else scheme.outline
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(color.swatchColor)
                    .border(1.dp, scheme.outline, CircleShape)
            )
            Spacer(Modifier.width(8.dp))
            Text(color.label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun PdfMarksListDialog(
    source: OriginalPdfSource, count: Int,
    marks: List<PdfMark>,
    resolutions: Map<String, PdfMarkResolution>,
    restricted: Boolean,
    onJump: (Int) -> Unit,
    onEdit: (PdfMark) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val tabs = listOf("Contents", "Bookmarks", "Quotes")
    var tab by remember { mutableIntStateOf(0) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
            Column {
                AuloudTopAppBar(title = source.title.ifBlank { "Saved marks" }, onBack = onDismiss)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    tabs.forEachIndexed { index, label ->
                        Text(label, modifier = Modifier
                            .selectable(tab == index, role = Role.Tab) { tab = index }
                            .padding(horizontal = 12.dp, vertical = 14.dp),
                            color = if (tab == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    if (tab == 0) {
                        PdfOutlineList(source, count, onJump)
                    } else {
                        val kind = if (tab == 1) PdfMarkKind.BOOKMARK else PdfMarkKind.HIGHLIGHT
                        val shown = marks.filter { it.kind == kind }
                        if (shown.isEmpty()) {
                            Text(if (tab == 1) "Bookmarks will appear here" else "Saved quotes will appear here")
                        } else {
                            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (restricted && tab == 2) item {
                                    Text("Text access is restricted. Saved highlights cannot be verified.")
                                }
                                items(shown, key = { it.id }) { mark ->
                                    PdfMarkRow(
                                        mark = mark,
                                        resolution = if (tab == 2) resolutions[mark.id] else null,
                                        onJump = { onJump(mark.page) },
                                        onEdit = { onEdit(mark) },
                                        onRemove = { onRemove(mark.id) }
                                    )
                                    HorizontalDivider()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfMarkRow(
    mark: PdfMark,
    resolution: PdfMarkResolution?,
    onJump: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (mark.kind == PdfMarkKind.HIGHLIGHT) {
                Box(
                    Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(mark.color.swatchColor)
                        .border(1.dp, scheme.outline, CircleShape)
                )
            }
            val header = when (mark.kind) {
                PdfMarkKind.BOOKMARK -> "Bookmark · Page ${mark.page}"
                PdfMarkKind.HIGHLIGHT -> "${mark.color.label} highlight · Page ${mark.page}"
            }
            Text(header, style = MaterialTheme.typography.labelLarge)
        }
        resolutionMessage(resolution)?.let { warning ->
            Text(
                text = warning,
                color = scheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }
        val quote = mark.anchor?.quote.orEmpty()
        if (quote.isNotBlank()) {
            Text(
                text = quote,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (mark.note.isNotBlank()) {
            Text(
                text = "Note: ${mark.note}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            TextButton(
                onClick = onJump,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Go to page") }
            TextButton(
                onClick = onEdit,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Edit") }
            TextButton(
                onClick = onRemove,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Remove") }
        }
    }
}

private fun resolutionMessage(resolution: PdfMarkResolution?): String? = when (resolution) {
    PdfMarkResolution.UNRESOLVED -> "Unresolved: page text has changed."
    PdfMarkResolution.RESTRICTED -> "Text access restricted. Highlight hidden on page."
    PdfMarkResolution.UNAVAILABLE -> "Could not read page text to verify highlight."
    PdfMarkResolution.RESOLVED, PdfMarkResolution.UNCHECKED, null -> null
}
