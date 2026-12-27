package app.auloud.player.library

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import app.auloud.player.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import app.auloud.player.ui.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.auloud.player.R
import app.auloud.player.reader.ReaderMode
import app.auloud.player.render.staleChipText
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.AuloudListRow
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.ui.EmptyState
import app.auloud.player.ui.OnAirChip
import app.auloud.player.ui.StatusChip
import app.auloud.player.ui.bookStatusOf
import app.auloud.player.ui.renderJobLine
import app.auloud.player.ui.theme.CueTextStyle
import coil.compose.AsyncImage

private val CoverShape = RoundedCornerShape(4.dp)
private val SCREEN_PADDING = 16.dp
/** Bottom padding that keeps the last row clear of the FAB. */
private val FAB_CLEARANCE = 88.dp

/**
 * WP5 + RD3: library screen. Narrow recomposition scopes for the slow Tab E:
 * rows take a stable [BookUiModel] plus a callback, and Lazy items are keyed
 * by book id. Covers load through Coil [AsyncImage], which decodes at the
 * laid-out size (never full size) -- never `SubcomposeAsyncImage` in a
 * scrolling list. Cover grid from 600 dp, list below (DESIGN.md).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    state: LibraryUiState,
    onRescan: () -> Unit,
    onRetryPermission: () -> Unit,
    onBookSelected: (String) -> Unit,
    onContinueBook: (String, ReaderMode) -> Unit,
    savedReaderMode: ReaderMode,
    onImportDocument: () -> Unit = {},
    onReceiveWifi: () -> Unit = {},
    onDeleteBook: (String) -> Unit = {},
    /** RD4: the book that is playing now (its card shows the On air chip), or null. */
    onAirBookId: String? = null,
    modifier: Modifier = Modifier,
    /** Opens audio generation for eligible none/partial books; defaults to [onBookSelected]. */
    onGenerateBook: (String) -> Unit = onBookSelected,
    onToggleFavorite: (String) -> Unit,
    onSelectFilter: (LibraryFilter) -> Unit
) {
    if (!state.hasPermission) {
        NoPermissionState(onRetryPermission, modifier)
        return
    }
    // IN8: delete confirmation target (dialog state lives here; the
    // ViewModel only sees the confirmed id).
    var pendingDelete by remember { mutableStateOf<BookUiModel?>(null) }
    var showAddSheet by remember { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            AuloudTopAppBar(
                title = "Library",
                actions = {
                    AppBarAction(R.drawable.ic_refresh, "Rescan books", onRescan, enabled = !state.isScanning)
                }
            )
            if (state.isScanning) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                (state.isLoading || state.isScanning) && state.books.isEmpty() && state.errors.isEmpty() -> Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(8.dp))
                    Text(if (state.isScanning) "Scanning books folder…" else "Loading books…")
                }
                state.books.isEmpty() && state.errors.isEmpty() -> EmptyState(
                    headline = "Add your first book",
                    body = "Import an EPUB or PDF, copy a book folder, or receive one from Scribe over Wi-Fi.",
                    actionLabel = "Add book",
                    onAction = { showAddSheet = true },
                    icon = R.drawable.ic_menu_book
                )
                else -> LibraryBooks(
                    state = state,
                    visibleBooks = state.visibleBooks,
                    activeFilter = state.filter,
                    effectiveFavoriteIds = state.favoriteBookIds,
                    onSelectFilter = onSelectFilter,
                    onBookSelected = onBookSelected,
                    onContinueBook = onContinueBook,
                    onGenerateBook = onGenerateBook,
                    onToggleFavorite = onToggleFavorite,
                    onDeleteRequest = { pendingDelete = it },
                    onAirBookId = onAirBookId,
                    savedReaderMode = savedReaderMode,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        ExtendedFloatingActionButton(
            onClick = { showAddSheet = true },
            icon = { AuloudIcon(R.drawable.ic_add, null) },
            text = { Text("Add book") },
            // The FAB's label text does not reach the accessibility tree on the device, so name it here.
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).semantics { contentDescription = "Add book" }
        )
        if (showAddSheet) {
            ModalBottomSheet(onDismissRequest = { showAddSheet = false }) {
                val pick = { action: () -> Unit -> showAddSheet = false; action() }
                AuloudListRow(
                    "Import EPUB or PDF",
                    Modifier.clickable(role = Role.Button) { pick(onImportDocument) },
                    supporting = "Pick a file to read or listen to on this device"
                )
                AuloudListRow(
                    "Copy a book",
                    Modifier.clickable(role = Role.Button) { pick(onRescan) },
                    supporting = "Copy a book folder into the books folder, then tap here to rescan"
                )
                // Slice 20 TR1: Wi-Fi bundle receive (tablet-hosts, same network).
                AuloudListRow(
                    "Receive over Wi-Fi",
                    Modifier.clickable(role = Role.Button) { pick(onReceiveWifi) },
                    supporting = "Get a book from Scribe on the same network"
                )
                Spacer(Modifier.height(24.dp))
            }
        }
        pendingDelete?.let { book ->
            DeleteConfirmDialog(
                title = book.title,
                onConfirm = {
                    onDeleteBook(book.id)
                    pendingDelete = null
                },
                onDismiss = { pendingDelete = null }
            )
        }
    }
}

@Composable
private fun LibraryBooks(
    state: LibraryUiState,
    visibleBooks: List<BookUiModel>,
    activeFilter: LibraryFilter,
    effectiveFavoriteIds: Set<String>,
    onSelectFilter: (LibraryFilter) -> Unit,
    onBookSelected: (String) -> Unit,
    onContinueBook: (String, ReaderMode) -> Unit,
    onGenerateBook: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onDeleteRequest: (BookUiModel) -> Unit,
    onAirBookId: String?,
    savedReaderMode: ReaderMode,
    modifier: Modifier = Modifier
) {
    val continueBook = when (activeFilter) {
        LibraryFilter.All, LibraryFilter.Recent -> state.continueBook
        LibraryFilter.Favorites -> state.continueBook?.takeIf { it.book.id in effectiveFavoriteIds }
    }
    Column(modifier = modifier.fillMaxSize()) {
        if (state.books.isNotEmpty()) {
            LibraryFilterBar(
                selected = activeFilter,
                onSelect = onSelectFilter
            )
        }
        if (activeFilter != LibraryFilter.All && visibleBooks.isEmpty()) {
            val (headline, body) = libraryFilterEmptyCopy(activeFilter)
            EmptyState(
                headline = headline,
                body = body,
                actionLabel = "Show all books",
                onAction = { onSelectFilter(LibraryFilter.All) },
                icon = if (activeFilter == LibraryFilter.Favorites) R.drawable.ic_voice_star else R.drawable.ic_menu_book,
                modifier = Modifier.weight(1f)
            )
            return@Column
        }
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val topPadding = if (state.books.isNotEmpty()) 8.dp else SCREEN_PADDING
            val contentPadding = PaddingValues(
                start = SCREEN_PADDING, end = SCREEN_PADDING, top = topPadding, bottom = FAB_CLEARANCE
            )
            val showErrors = activeFilter == LibraryFilter.All && state.errors.isNotEmpty()
            if (libraryLayoutFor(maxWidth.value.toInt()) == LibraryLayout.Grid) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(gridColumnsFor(maxWidth.value.toInt())),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPadding,
                    horizontalArrangement = Arrangement.spacedBy(GRID_GAP_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(GRID_GAP_DP.dp)
                ) {
                    continueBook?.let { recent ->
                        item(key = "continue-book", span = { GridItemSpan(maxLineSpan) }) {
                            ContinueBookRow(recent, recent.mode(savedReaderMode), onContinueBook)
                        }
                    }
                    items(visibleBooks, key = { it.id }) { book ->
                        BookCard(
                            book = book,
                            onBookSelected = onBookSelected,
                            onRead = { onContinueBook(book.id, ReaderMode.Read) },
                            onListen = { onContinueBook(book.id, ReaderMode.Listen) },
                            onGenerate = { onGenerateBook(book.id) },
                            onToggleFavorite = { onToggleFavorite(book.id) },
                            onDeleteRequest = onDeleteRequest,
                            onAir = book.id == onAirBookId
                        )
                    }
                    if (showErrors) {
                        item(key = "skipped-header", span = { GridItemSpan(maxLineSpan) }) { SkippedHeader() }
                        items(state.errors.size, key = { "error:$it" }, span = { GridItemSpan(maxLineSpan) }) {
                            ImportErrorRow(state.errors[it])
                        }
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
                    continueBook?.let { recent ->
                        item(key = "continue-book") {
                            ContinueBookRow(recent, recent.mode(savedReaderMode), onContinueBook)
                        }
                    }
                    items(visibleBooks, key = { it.id }) { book ->
                        BookRow(
                            book = book,
                            onBookSelected = onBookSelected,
                            onRead = { onContinueBook(book.id, ReaderMode.Read) },
                            onListen = { onContinueBook(book.id, ReaderMode.Listen) },
                            onGenerate = { onGenerateBook(book.id) },
                            onToggleFavorite = { onToggleFavorite(book.id) },
                            onDeleteRequest = onDeleteRequest,
                            onAir = book.id == onAirBookId
                        )
                    }
                    if (showErrors) {
                        item(key = "skipped-header") { SkippedHeader() }
                        // Index keys: error labels are display names (two folders can
                        // share a tail like "Auloud"), so the dir alone is not unique.
                        items(state.errors.size, key = { index -> "error:$index" }) { index ->
                            ImportErrorRow(state.errors[index])
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryFilterBar(
    selected: LibraryFilter,
    onSelect: (LibraryFilter) -> Unit,
    modifier: Modifier = Modifier
) {
    val filters = LibraryFilter.entries
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SCREEN_PADDING, vertical = 8.dp)
    ) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth()
        ) {
            filters.forEachIndexed { index, filter ->
                SegmentedButton(
                    selected = selected == filter,
                    onClick = { onSelect(filter) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = filters.size)
                ) {
                    Text(filter.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ContinueBookRow(recent: ContinueBook, mode: ReaderMode, onContinue: (String, ReaderMode) -> Unit) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        AuloudListRow(
            label = "Continue ${recent.book.title}",
            modifier = Modifier.clickable(role = Role.Button) { onContinue(recent.book.id, mode) },
            supporting = continueSupportingText(recent, mode)
        )
    }
}

@Composable
private fun SkippedHeader() {
    Text(
        text = "Skipped books",
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 16.dp)
    )
}

/** Status chip, job/stale text, progress line (timed or streaming) and progress bar. */
@Composable
private fun BookMeta(book: BookUiModel, onAir: Boolean) {
    // On air replaces the status chip: both together wrap and make the card taller than its neighbours.
    if (onAir) OnAirChip()
    else bookStatusOf(book.renderState, book.renderJob, book.isMissing)?.let { StatusChip(it) }
    // RN9: only a live job or a failure adds text beyond the status word.
    // VS5: stale chip text ("N chapters need new audio").
    listOfNotNull(renderJobLine(book.renderJob), staleChipText(book.staleChapters)).forEach {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (book.isMissing) {
        Text(
            text = "Unavailable — folder not found",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    } else {
        libraryProgressText(book)?.let { progressLine ->
            Text(
                text = progressLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        // Null for stream-only books (no ms to map): no bar, not 0%.
        book.progressFraction?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
    }
}

@Composable
private fun BookCard(
    book: BookUiModel,
    onBookSelected: (String) -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit,
    onGenerate: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDeleteRequest: (BookUiModel) -> Unit,
    onAir: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth().clickable { onBookSelected(book.id) },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        // Favorite and overflow buttons overlay the cover's top corners so the title keeps the full column width.
        var menuOpen by remember { mutableStateOf(false) }
        Box {
            BookCover(book, Modifier.width(COVER_WIDTH_DP.dp).height((COVER_WIDTH_DP * 3 / 2).dp), titleTopInset = 52.dp)
            // The menu anchors to the whole cover so it opens from the cover's left edge, not over the next book.
            Box(Modifier.matchParentSize().align(Alignment.TopStart)) {
                BookActionsMenu(
                    book = book,
                    open = menuOpen,
                    onDismiss = { menuOpen = false },
                    onRead = onRead,
                    onListen = onListen,
                    onGenerate = onGenerate,
                    onToggleFavorite = onToggleFavorite,
                    onDelete = { onDeleteRequest(book) }
                )
            }
            BookFavoriteButton(
                book = book,
                onToggle = onToggleFavorite,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                onCover = true
            )
            BookOverflowMenu(
                book = book,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                onCover = true,
                onOpen = { menuOpen = true },
                onRead = onRead,
                onListen = onListen,
                onGenerate = onGenerate,
                onToggleFavorite = onToggleFavorite,
                onDelete = { onDeleteRequest(book) }
            )
        }
        Column(Modifier.width(COVER_WIDTH_DP.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(book.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                book.author ?: "Unknown author",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            BookMeta(book, onAir)
        }
    }
}

@Composable
private fun BookRow(
    book: BookUiModel,
    onBookSelected: (String) -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit,
    onGenerate: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDeleteRequest: (BookUiModel) -> Unit,
    onAir: Boolean,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onBookSelected(book.id) }
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BookCover(book, Modifier.size(width = 56.dp, height = 84.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(book.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                book.author ?: "Unknown author",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            BookMeta(book, onAir)
        }
        BookFavoriteButton(book = book, onToggle = onToggleFavorite)
        BookOverflowMenu(
            book = book,
            onRead = onRead,
            onListen = onListen,
            onGenerate = onGenerate,
            onToggleFavorite = onToggleFavorite,
            onDelete = { onDeleteRequest(book) }
        )
    }
}

@Composable
private fun BookFavoriteButton(
    book: BookUiModel,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onCover: Boolean = false
) {
    val scheme = MaterialTheme.colorScheme
    val tint = if (book.isFavorite) scheme.primary else scheme.onSurface
    CompositionLocalProvider(LocalContentColor provides tint) {
        IconToggleButton(
            checked = book.isFavorite,
            onCheckedChange = { onToggle() },
            modifier = if (onCover) modifier.background(scheme.surfaceContainerHigh, CircleShape) else modifier
        ) {
            AuloudIcon(
                id = if (book.isFavorite) R.drawable.ic_voice_star_filled else R.drawable.ic_voice_star,
                contentDescription = if (book.isFavorite) {
                    "Remove ${book.title} from favorites"
                } else {
                    "Add ${book.title} to favorites"
                }
            )
        }
    }
}

/** One 48 dp "More options" button with explicit Read, Listen, Generate audiobook, Favorite and Delete actions. */
@Composable
private fun BookOverflowMenu(
    book: BookUiModel,
    modifier: Modifier = Modifier,
    onCover: Boolean = false,
    onOpen: () -> Unit = {},
    onRead: () -> Unit,
    onListen: () -> Unit,
    onGenerate: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        // On a cover the icon sits on an opaque round ground so it reads on any art (no transparency, no shadow).
        val scheme = MaterialTheme.colorScheme
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
            AppBarAction(
                R.drawable.ic_more_vert,
                "More options for ${book.title}",
                { if (onCover) onOpen() else open = true },
                modifier = if (onCover) Modifier.background(scheme.surfaceContainerHigh, CircleShape) else Modifier
            )
        }
        // On a cover the card owns the menu (BookActionsMenu) so it can anchor to the whole cover.
        if (!onCover) {
            BookActionsMenu(
                book = book,
                open = open,
                onDismiss = { open = false },
                onRead = onRead,
                onListen = onListen,
                onGenerate = onGenerate,
                onToggleFavorite = onToggleFavorite,
                onDelete = onDelete
            )
        }
    }
}

@Composable
private fun BookActionsMenu(
    book: BookUiModel,
    open: Boolean,
    onDismiss: () -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit,
    onGenerate: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit
) {
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        if (canOpenBook(book)) {
            DropdownMenuItem(text = { Text("Read") }, onClick = { onDismiss(); onRead() })
            DropdownMenuItem(text = { Text("Listen") }, onClick = { onDismiss(); onListen() })
            if (canGenerateAudiobook(book)) {
                DropdownMenuItem(
                    text = { Text("Generate audiobook") },
                    onClick = { onDismiss(); onGenerate() }
                )
            }
        }
        DropdownMenuItem(
            text = { Text(if (book.isFavorite) "Remove from favorites" else "Add to favorites") },
            onClick = { onDismiss(); onToggleFavorite() }
        )
        DropdownMenuItem(text = { Text("Delete") }, onClick = { onDismiss(); onDelete() })
    }
}

@Composable
private fun DeleteConfirmDialog(
    title: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Delete") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Keep") }
        },
        title = { Text("Delete this book?") },
        text = { Text("“$title” and its folder will be removed from this device.") },
        modifier = modifier
    )
}

@Composable
internal fun BookCover(book: BookUiModel, modifier: Modifier = Modifier, titleTopInset: Dp = 0.dp) {
    val shaped = modifier.clip(CoverShape).border(BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant), CoverShape)
    // CP4 cover policy: covers resolve at import through
    // `BundleStorage.coverUri` (file path or SAF content:// URI) and load
    // through Coil, which decodes at the laid-out size. Legacy tokens fall
    // through Coil's error drawable, never a crash.
    if (book.coverPath != null) {
        val placeholder = painterResource(R.drawable.ic_book_placeholder)
        AsyncImage(
            model = book.coverPath,
            contentDescription = null,
            modifier = shaped,
            contentScale = ContentScale.Crop,
            placeholder = placeholder,
            error = placeholder
        )
    } else {
        GeneratedCover(book, shaped, titleTopInset)
    }
}

/** DESIGN.md generated cover: container ground by title hash, serif title, author in cue type. */
@Composable
private fun GeneratedCover(book: BookUiModel, modifier: Modifier = Modifier, titleTopInset: Dp = 0.dp) {
    val scheme = MaterialTheme.colorScheme
    val ground = if (book.title.hashCode() and 1 == 0) scheme.primaryContainer else scheme.secondaryContainer
    val ink = if (ground == scheme.primaryContainer) scheme.onPrimaryContainer else scheme.onSecondaryContainer
    BoxWithConstraints(modifier = modifier.background(ground)) {
        // Thumbnails (Now playing bar, compact list) cannot fit a title: draw the first letter only.
        if (maxWidth < THUMBNAIL_COVER_MAX_WIDTH) {
            Text(
                book.title.trim().take(1).uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = ink,
                modifier = Modifier.align(Alignment.Center)
            )
            return@BoxWithConstraints
        }
        GeneratedCoverText(book, ink, titleTopInset)
    }
}

private val THUMBNAIL_COVER_MAX_WIDTH = 72.dp

@Composable
private fun GeneratedCoverText(book: BookUiModel, ink: androidx.compose.ui.graphics.Color, titleTopInset: Dp) {
    Column(
        modifier = Modifier.fillMaxSize().padding(start = 8.dp, top = 8.dp + titleTopInset, end = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Text(book.title, style = MaterialTheme.typography.titleSmall, color = ink, maxLines = if (titleTopInset > 0.dp) 3 else 4, overflow = TextOverflow.Ellipsis)
        Text(book.author ?: "", style = CueTextStyle, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ImportErrorRow(error: ImportError, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            text = error.bundleDir,
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = error.reason,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun NoPermissionState(onRetryPermission: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("Auloud needs storage access to find your books.")
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetryPermission) {
            Text("Grant access")
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(showBackground = true, fontScale = 1.3f)
@Composable
private fun BookCardLargeText() = app.auloud.player.ui.theme.AuloudTheme(app.auloud.player.ui.theme.ThemeMode.Light) {
    androidx.compose.material3.Surface(color = MaterialTheme.colorScheme.background) {
        BookCard(
            book = BookUiModel("b", "A Rather Long Book Title For Large Text", "A. Writer", null, 3_000_000L, 0.3f, false, "dir"),
            onBookSelected = {},
            onRead = {},
            onListen = {},
            onGenerate = {},
            onToggleFavorite = {},
            onDeleteRequest = {},
            onAir = false,
            modifier = Modifier.padding(16.dp)
        )
    }
}
