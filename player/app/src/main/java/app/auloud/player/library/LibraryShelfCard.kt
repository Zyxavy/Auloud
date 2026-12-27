package app.auloud.player.library

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.auloud.player.R
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.theme.SourceSerif4
import coil.compose.AsyncImage

private val ShelfCardShape = RoundedCornerShape(6.dp)
private val ShelfCoverShape = RoundedCornerShape(2.dp)
private val ShelfCoverWidth = 84.dp
private val ShelfCoverHeight = 126.dp

/**
 * Compact cover-left rectangular shelf card for both the 2-column
 * tablet shelf and single-column phone list. Narrow recomposition scope:
 * takes a stable [BookUiModel] plus callbacks.
 */
@Composable
internal fun LibraryShelfCard(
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
    var menuOpen by remember { mutableStateOf(false) }
    val metadataLine = remember(book.author, book.pdfCoverSource, book.renderState, book.renderJob, book.isMissing, book.durationMs, onAir) {
        buildShelfMetadataLine(book, onAir)
    }
    val secondaryLine = remember(book.isMissing, book.renderJob, book.staleChapters, book.progressChapterIndex, book.progressSentenceSid, book.progressPositionMs, book.progressFraction, book.durationMs) {
        buildShelfSecondaryLine(book)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(ShelfCardShape)
            .clickable { onBookSelected(book.id) },
        shape = ShelfCardShape,
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 138.dp)
                .padding(6.dp),
            verticalAlignment = Alignment.Top
        ) {
            ShelfBookCover(
                book = book,
                modifier = Modifier
                    .width(ShelfCoverWidth)
                    .height(ShelfCoverHeight)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = ShelfCoverHeight)
                    .padding(start = 10.dp, end = 2.dp, top = 2.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = book.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (onAir) {
                        ShelfOnAirBadge()
                    }
                    if (metadataLine.isNotEmpty()) {
                        Text(
                            text = metadataLine,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (secondaryLine != null) {
                        Text(
                            text = secondaryLine,
                            color = if (book.isMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Column {
                    Spacer(Modifier.height(8.dp))
                    ShelfHairlineRule(
                        progressFraction = if (book.isMissing) null else book.progressFraction
                    )
                    Spacer(Modifier.height(2.dp))
                    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val room = maxWidth
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CompactFavoriteIconButton(
                                book = book,
                                onToggle = onToggleFavorite
                            )
                            if (room >= 192.dp) {
                                CompactCardIconButton(
                                    icon = R.drawable.ic_menu_book,
                                    contentDescription = "Read ${book.title}",
                                    enabled = canOpenBook(book),
                                    onClick = onRead
                                )
                                CompactCardIconButton(
                                    icon = R.drawable.ic_headphones,
                                    contentDescription = "Listen to ${book.title}",
                                    enabled = canOpenBook(book),
                                    tint = if (onAir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    onClick = onListen
                                )
                            }
                            if (room >= 240.dp && canGenerateAudiobook(book)) {
                                CompactCardIconButton(
                                    icon = R.drawable.ic_record_voice,
                                    contentDescription = "Generate audiobook for ${book.title}",
                                    onClick = onGenerate
                                )
                            }
                            Box {
                                CompactCardIconButton(
                                    icon = R.drawable.ic_more_vert,
                                    contentDescription = "More options for ${book.title}",
                                    onClick = { menuOpen = true }
                                )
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
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShelfOnAirBadge() {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                Modifier
                    .size(6.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
            )
            Text(
                text = "On air",
                color = MaterialTheme.colorScheme.primary,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * Signature hairline divider with endpoint dots above the card action row.
 * Highlights reading progress in the accent color when [progressFraction] is > 0.
 */
@Composable
private fun ShelfHairlineRule(
    progressFraction: Float?,
    modifier: Modifier = Modifier
) {
    val clamped = progressFraction?.coerceIn(0f, 1f) ?: 0f
    val palette = MaterialTheme.colorScheme
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
    ) {
        val y = size.height / 2f
        val dotRadius = 2.dp.toPx()
        val startX = dotRadius + 1.dp.toPx()
        val endX = (size.width - dotRadius - 1.dp.toPx()).coerceAtLeast(startX)
        val strokeWidth = 1.dp.toPx()

        drawLine(
            color = palette.outlineVariant,
            start = Offset(startX, y),
            end = Offset(endX, y),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round
        )
        drawCircle(
            color = if (clamped > 0f) palette.primary else palette.outline,
            radius = dotRadius,
            center = Offset(startX, y)
        )
        drawCircle(
            color = palette.outline,
            radius = dotRadius,
            center = Offset(endX, y)
        )
        if (clamped > 0f && endX > startX) {
            val progressX = startX + (endX - startX) * clamped
            drawLine(
                color = palette.primary,
                start = Offset(startX, y),
                end = Offset(progressX, y),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawCircle(
                color = palette.primary,
                radius = dotRadius + 0.5.dp.toPx(),
                center = Offset(progressX, y)
            )
        }
    }
}

@Composable
private fun CompactFavoriteIconButton(
    book: BookUiModel,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = if (book.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val description = if (book.isFavorite) {
        "Remove ${book.title} from favorites"
    } else {
        "Add ${book.title} to favorites"
    }
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .toggleable(
                value = book.isFavorite,
                role = Role.Checkbox,
                onValueChange = { onToggle() }
            ),
        contentAlignment = Alignment.Center
    ) {
        CompositionLocalProvider(LocalContentColor provides tint) {
            AuloudIcon(
                id = if (book.isFavorite) R.drawable.ic_voice_star_filled else R.drawable.ic_voice_star,
                contentDescription = description,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun CompactCardIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    val resolvedTint = if (enabled) tint else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        CompositionLocalProvider(LocalContentColor provides resolvedTint) {
            AuloudIcon(
                id = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
internal fun ShelfBookCover(
    book: BookUiModel,
    modifier: Modifier = Modifier
) {
    val shaped = modifier
        .clip(ShelfCoverShape)
        .border(BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant), ShelfCoverShape)
    val renderedPdf = if (book.coverPath.isNullOrBlank()) pdfCover(book) else null
    when {
        !book.coverPath.isNullOrBlank() -> {
            val placeholder = painterResource(R.drawable.ic_book_placeholder)
            AsyncImage(
                model = book.coverPath,
                contentDescription = null,
                modifier = shaped.background(MaterialTheme.colorScheme.secondaryContainer),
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
            ShelfFallbackCover(book = book, modifier = shaped)
        }
    }
}

/** High-contrast paper cover fallback so coverless books match the crisp rectangular cover silhouettes. */
@Composable
private fun ShelfFallbackCover(
    book: BookUiModel,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.background(MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(MaterialTheme.colorScheme.background)
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = book.title,
                fontFamily = SourceSerif4,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
            val footer = book.author?.takeIf { it.isNotBlank() }
                ?: if (book.pdfCoverSource != null) "PDF" else ""
            if (footer.isNotEmpty()) {
                Text(
                    text = footer,
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 9.sp,
                    lineHeight = 12.sp,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun BookActionsMenu(
    book: BookUiModel,
    open: Boolean,
    onDismiss: () -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit,
    onGenerate: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit
) {
    DropdownMenu(
        expanded = open,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        if (canOpenBook(book)) {
            DropdownMenuItem(
                text = { Text("Read", color = MaterialTheme.colorScheme.onSurface) },
                onClick = { onDismiss(); onRead() }
            )
            DropdownMenuItem(
                text = { Text("Listen", color = MaterialTheme.colorScheme.onSurface) },
                onClick = { onDismiss(); onListen() }
            )
            if (canGenerateAudiobook(book)) {
                DropdownMenuItem(
                    text = { Text("Generate audiobook", color = MaterialTheme.colorScheme.onSurface) },
                    onClick = { onDismiss(); onGenerate() }
                )
            }
        }
        DropdownMenuItem(
            text = {
                Text(
                    text = if (book.isFavorite) "Remove from favorites" else "Add to favorites",
                    color = MaterialTheme.colorScheme.onSurface
                )
            },
            onClick = { onDismiss(); onToggleFavorite() }
        )
        DropdownMenuItem(
            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
            onClick = { onDismiss(); onDelete() }
        )
    }
}
