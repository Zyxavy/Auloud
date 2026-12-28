package app.auloud.player.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.auloud.player.R
import app.auloud.player.reader.ReaderMode
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.Button
import app.auloud.player.ui.TextButton
import app.auloud.player.ui.theme.CueTextStyle
import coil.compose.AsyncImage

private val CoverShape = RoundedCornerShape(4.dp)
private val SHELF_PADDING = 8.dp
private val SHELF_GAP = 8.dp

/** Bottom padding that keeps the last row clear of the circular `+` FAB. */
private val FAB_CLEARANCE = 84.dp

/**
 * WP5 + RD3 + shelf refresh: library screen with top bar, compact
 * two-column tablet shelf (single column on phone), cover-left cards
 * on background, and circular `+` FAB. Narrow recomposition
 * scopes for the slow Tab E: items are keyed by book id and covers load
 * through Coil [AsyncImage] (or lazy [pdfCover]) at laid-out size.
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
    /** RD4: the book that is playing now (its card shows the On air badge), or null. */
    onAirBookId: String? = null,
    modifier: Modifier = Modifier,
    /** Opens audio generation for eligible none/partial books; defaults to [onBookSelected]. */
    onGenerateBook: (String) -> Unit = onBookSelected,
    onToggleFavorite: (String) -> Unit,
    onSelectFilter: (LibraryFilter) -> Unit,
    /** Opens the host navigation menu from the top-bar hamburger button. */
    onOpenMenu: (() -> Unit)? = null
) {
    var pendingDelete by remember { mutableStateOf<BookUiModel?>(null) }
    var showAddSheet by remember { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    BackHandler(enabled = searchOpen) {
        searchOpen = false
        searchQuery = ""
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            LibraryTopBar(
                searchOpen = searchOpen,
                searchQuery = searchQuery,
                onSearchQueryChange = { searchQuery = it },
                onOpenSearch = { searchOpen = true },
                onCloseSearch = {
                    searchOpen = false
                    searchQuery = ""
                },
                onOpenMenu = onOpenMenu,
                isScanning = state.isScanning,
                activeFilter = state.filter,
                onSelectFilter = onSelectFilter,
                onRescan = onRescan,
                onImportDocument = onImportDocument,
                onReceiveWifi = onReceiveWifi,
                showLibraryActions = state.hasPermission
            )
            if (state.isScanning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.outlineVariant
                )
            }
            when {
                !state.hasPermission -> NoPermissionState(
                    onRetryPermission = onRetryPermission,
                    modifier = Modifier.weight(1f)
                )
                (state.isLoading || state.isScanning) && state.books.isEmpty() && state.errors.isEmpty() -> Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (state.isScanning) "Scanning books folder..." else "Loading books...",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                state.books.isEmpty() && state.errors.isEmpty() -> ShelfEmptyState(
                    headline = "Add your first book",
                    body = "Import an EPUB or PDF, copy a book folder, or receive one from Scribe over Wi-Fi.",
                    actionLabel = "Add book",
                    onAction = { showAddSheet = true },
                    icon = R.drawable.ic_menu_book,
                    modifier = Modifier.weight(1f)
                )
                else -> LibraryBooks(
                    state = state,
                    visibleBooks = state.visibleBooks,
                    activeFilter = state.filter,
                    effectiveFavoriteIds = state.favoriteBookIds,
                    searchQuery = searchQuery,
                    onClearSearch = { searchQuery = "" },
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

        if (state.hasPermission) {
            FloatingActionButton(
                onClick = { showAddSheet = true },
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 4.dp,
                    pressedElevation = 6.dp
                ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .size(56.dp)
                    .semantics { contentDescription = "Add book" }
            ) {
                AuloudIcon(
                    id = R.drawable.ic_add,
                    contentDescription = null,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        if (showAddSheet) {
            ModalBottomSheet(
                onDismissRequest = { showAddSheet = false },
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface
            ) {
                val pick = { action: () -> Unit -> showAddSheet = false; action() }
                LibrarySheetRow(
                    label = "Import EPUB or PDF",
                    supporting = "Pick a file to read or listen to on this device",
                    icon = R.drawable.ic_menu_book,
                    onClick = { pick(onImportDocument) }
                )
                LibrarySheetRow(
                    label = "Copy a book",
                    supporting = "Copy a book folder into the books folder, then tap here to rescan",
                    icon = R.drawable.ic_folder,
                    onClick = { pick(onRescan) }
                )
                LibrarySheetRow(
                    label = "Receive over Wi-Fi",
                    supporting = "Get a book from Scribe on the same network",
                    icon = R.drawable.ic_wifi,
                    onClick = { pick(onReceiveWifi) }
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
private fun LibraryTopBar(
    searchOpen: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onOpenSearch: () -> Unit,
    onCloseSearch: () -> Unit,
    onOpenMenu: (() -> Unit)?,
    isScanning: Boolean,
    activeFilter: LibraryFilter,
    onSelectFilter: (LibraryFilter) -> Unit,
    onRescan: () -> Unit,
    onImportDocument: () -> Unit,
    onReceiveWifi: () -> Unit,
    showLibraryActions: Boolean
) {
    var overflowOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
    ) {
        if (searchOpen && showLibraryActions) {
            val focusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onCloseSearch) {
                    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                        AuloudIcon(R.drawable.ic_arrow_back, "Close search")
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "Search books & documents",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 16.sp,
                            lineHeight = 22.sp
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Clear search",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 4.dp)
            ) {
                val centerTitle = maxWidth >= 460.dp
                if (centerTitle) {
                    if (onOpenMenu != null) IconButton(
                        onClick = onOpenMenu,
                        modifier = Modifier.align(Alignment.CenterStart)
                    ) {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                            AuloudIcon(R.drawable.ic_menu, "Open menu")
                        }
                    }
                    Text(
                        text = "Books & documents",
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 18.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 104.dp)
                    )
                    if (showLibraryActions) {
                        Row(
                            modifier = Modifier.align(Alignment.CenterEnd),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LibraryTopBarActions(
                                overflowOpen = overflowOpen,
                                onOpenSearch = onOpenSearch,
                                onToggleOverflow = { overflowOpen = it },
                                isScanning = isScanning,
                                activeFilter = activeFilter,
                                onSelectFilter = onSelectFilter,
                                onRescan = onRescan,
                                onImportDocument = onImportDocument,
                                onReceiveWifi = onReceiveWifi
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (onOpenMenu != null) IconButton(onClick = onOpenMenu) {
                            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                                AuloudIcon(R.drawable.ic_menu, "Open menu")
                            }
                        }
                        Text(
                            text = "Books & documents",
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 18.sp,
                            lineHeight = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 4.dp)
                        )
                        if (showLibraryActions) {
                            LibraryTopBarActions(
                                overflowOpen = overflowOpen,
                                onOpenSearch = onOpenSearch,
                                onToggleOverflow = { overflowOpen = it },
                                isScanning = isScanning,
                                activeFilter = activeFilter,
                                onSelectFilter = onSelectFilter,
                                onRescan = onRescan,
                                onImportDocument = onImportDocument,
                                onReceiveWifi = onReceiveWifi
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 1.dp)
    }
}

@Composable
private fun LibraryTopBarActions(
    overflowOpen: Boolean,
    onOpenSearch: () -> Unit,
    onToggleOverflow: (Boolean) -> Unit,
    isScanning: Boolean,
    activeFilter: LibraryFilter,
    onSelectFilter: (LibraryFilter) -> Unit,
    onRescan: () -> Unit,
    onImportDocument: () -> Unit,
    onReceiveWifi: () -> Unit
) {
    IconButton(onClick = onOpenSearch) {
        Icon(
            imageVector = Icons.Filled.Search,
            contentDescription = "Search books",
            tint = MaterialTheme.colorScheme.onSurface
        )
    }
    Box {
        IconButton(onClick = { onToggleOverflow(true) }) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                AuloudIcon(R.drawable.ic_more_vert, "Library options")
            }
        }
        DropdownMenu(
            expanded = overflowOpen,
            onDismissRequest = { onToggleOverflow(false) },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = "Rescan books",
                        color = if (!isScanning) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
                    )
                },
                enabled = !isScanning,
                onClick = { onToggleOverflow(false); onRescan() }
            )
            DropdownMenuItem(
                text = { Text("Import EPUB or PDF", color = MaterialTheme.colorScheme.onSurface) },
                onClick = { onToggleOverflow(false); onImportDocument() }
            )
            DropdownMenuItem(
                text = { Text("Receive over Wi-Fi", color = MaterialTheme.colorScheme.onSurface) },
                onClick = { onToggleOverflow(false); onReceiveWifi() }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            LibraryFilter.entries.forEach { filter ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = filter.label,
                            color = if (activeFilter == filter) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    trailingIcon = if (activeFilter == filter) {
                        {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    } else null,
                    onClick = {
                        onToggleOverflow(false)
                        onSelectFilter(filter)
                    }
                )
            }
        }
    }
}

@Composable
private fun LibraryBooks(
    state: LibraryUiState,
    visibleBooks: List<BookUiModel>,
    activeFilter: LibraryFilter,
    effectiveFavoriteIds: Set<String>,
    searchQuery: String,
    onClearSearch: () -> Unit,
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
    val displayedBooks = remember(visibleBooks, searchQuery) {
        filterBooksByQuery(visibleBooks, searchQuery)
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (activeFilter != LibraryFilter.All) {
            LibraryFilterStrip(
                selected = activeFilter,
                onSelect = onSelectFilter
            )
        }
        if (activeFilter != LibraryFilter.All && visibleBooks.isEmpty()) {
            val (headline, body) = libraryFilterEmptyCopy(activeFilter)
            ShelfEmptyState(
                headline = headline,
                body = body,
                actionLabel = "Show all books",
                onAction = { onSelectFilter(LibraryFilter.All) },
                icon = if (activeFilter == LibraryFilter.Favorites) R.drawable.ic_voice_star else R.drawable.ic_menu_book,
                modifier = Modifier.weight(1f)
            )
            return@Column
        }
        if (searchQuery.isNotBlank() && displayedBooks.isEmpty()) {
            ShelfEmptyState(
                headline = "No matching books",
                body = "No books match \"${searchQuery.trim()}\".",
                actionLabel = "Clear search",
                onAction = onClearSearch,
                icon = R.drawable.ic_menu_book,
                modifier = Modifier.weight(1f)
            )
            return@Column
        }

        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val columns = shelfColumnsFor(maxWidth.value.toInt())
            val showErrors = activeFilter == LibraryFilter.All && searchQuery.isBlank() && state.errors.isNotEmpty()
            val showContinue = activeFilter == LibraryFilter.Recent && searchQuery.isBlank()

            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = SHELF_PADDING,
                    end = SHELF_PADDING,
                    top = SHELF_PADDING,
                    bottom = FAB_CLEARANCE
                ),
                horizontalArrangement = Arrangement.spacedBy(SHELF_GAP),
                verticalArrangement = Arrangement.spacedBy(SHELF_GAP)
            ) {
                if (showContinue && continueBook != null) {
                    item(key = "continue-book", span = { GridItemSpan(maxLineSpan) }) {
                        ContinueBookRow(
                            recent = continueBook,
                            mode = continueBook.mode(savedReaderMode),
                            onContinue = onContinueBook
                        )
                    }
                }
                items(displayedBooks, key = { it.id }) { book ->
                    LibraryShelfCard(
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
                    item(key = "skipped-header", span = { GridItemSpan(maxLineSpan) }) {
                        SkippedHeader()
                    }
                    // Index keys: error labels are display names (two folders can
                    // share a tail like "Auloud"), so the dir alone is not unique.
                    items(
                        count = state.errors.size,
                        key = { index -> "error:$index" },
                        span = { GridItemSpan(maxLineSpan) }
                    ) { index ->
                        ImportErrorRow(state.errors[index])
                    }
                }
            }
        }
    }
}

/** Slim filter bar keeping All, Recent, and Favorites one tap away. */
@Composable
private fun LibraryFilterStrip(
    selected: LibraryFilter,
    onSelect: (LibraryFilter) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LibraryFilter.entries.forEach { filter ->
                val active = selected == filter
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .selectable(
                            selected = active,
                            role = Role.Tab,
                            onClick = { onSelect(filter) }
                        )
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = filter.label,
                        color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (active) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .width(28.dp)
                                .height(2.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 1.dp)
    }
}

@Composable
private fun ContinueBookRow(
    recent: ContinueBook,
    mode: ReaderMode,
    onContinue: (String, ReaderMode) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(role = Role.Button) { onContinue(recent.book.id, mode) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
                    AuloudIcon(
                        id = R.drawable.ic_play_arrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Continue ${recent.book.title}",
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = continueSupportingText(recent, mode),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SkippedHeader() {
    Text(
        text = "Skipped books",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 8.dp, start = 4.dp, bottom = 2.dp)
    )
}

@Composable
private fun ImportErrorRow(error: ImportError, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text = error.bundleDir,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = error.reason,
                color = MaterialTheme.colorScheme.error,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )
        }
    }
}

@Composable
private fun LibrarySheetRow(
    label: String,
    supporting: String,
    icon: Int,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .defaultMinSize(minHeight = 68.dp)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
            AuloudIcon(icon, null, Modifier.size(24.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = supporting,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        }
    }
}

@Composable
private fun ShelfEmptyState(
    headline: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    icon: Int,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            AuloudIcon(icon, null, Modifier.size(48.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = headline,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = body,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onAction,
            modifier = Modifier.height(48.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text(actionLabel)
        }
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
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary)
            ) {
                Text("Keep")
            }
        },
        title = { Text("Delete this book?") },
        text = { Text("“$title” and its folder will be removed from this device.") },
        modifier = modifier
    )
}

@Composable
private fun NoPermissionState(onRetryPermission: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Auloud needs storage access to find your books.",
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onRetryPermission,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        ) {
            Text("Grant access")
        }
    }
}

/**
 * Shared cover renderer used by NowPlayingBar, PlayerScreen, and DocumentDetails.
 * Supports bundle covers via Coil, lazy PDF page 1 thumbnails via [pdfCover],
 * and the theme generated cover fallback.
 */
@Composable
internal fun BookCover(book: BookUiModel, modifier: Modifier = Modifier, titleTopInset: Dp = 0.dp) {
    val shaped = modifier.clip(CoverShape).border(BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant), CoverShape)
    val renderedPdf = if (book.coverPath.isNullOrBlank()) pdfCover(book) else null
    when {
        !book.coverPath.isNullOrBlank() -> {
            val placeholder = painterResource(R.drawable.ic_book_placeholder)
            AsyncImage(
                model = book.coverPath,
                contentDescription = null,
                modifier = shaped,
                contentScale = ContentScale.Crop,
                placeholder = placeholder,
                error = placeholder
            )
        }
        renderedPdf != null -> {
            Image(
                bitmap = renderedPdf.asImageBitmap(),
                contentDescription = null,
                modifier = shaped.background(Color.White),
                contentScale = ContentScale.Crop
            )
        }
        else -> {
            GeneratedCover(book, shaped, titleTopInset)
        }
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
private fun GeneratedCoverText(book: BookUiModel, ink: Color, titleTopInset: Dp) {
    Column(
        modifier = Modifier.fillMaxSize().padding(start = 8.dp, top = 8.dp + titleTopInset, end = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            book.title,
            style = MaterialTheme.typography.titleSmall,
            color = ink,
            maxLines = if (titleTopInset > 0.dp) 3 else 4,
            overflow = TextOverflow.Ellipsis
        )
        Text(book.author ?: "", style = CueTextStyle, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@androidx.compose.ui.tooling.preview.Preview(showBackground = true, fontScale = 1.3f)
@Composable
private fun BookCardLargeText() = app.auloud.player.ui.theme.AuloudTheme(app.auloud.player.ui.theme.ThemeMode.Dark) {
    Surface(color = MaterialTheme.colorScheme.background) {
        LibraryShelfCard(
            book = BookUiModel("b", "A Rather Long Book Title For Large Text", "A. Writer", null, 3_000_000L, 0.3f, false, "dir"),
            onBookSelected = {},
            onRead = {},
            onListen = {},
            onGenerate = {},
            onToggleFavorite = {},
            onDeleteRequest = {},
            onAir = false,
            modifier = Modifier.padding(12.dp)
        )
    }
}
