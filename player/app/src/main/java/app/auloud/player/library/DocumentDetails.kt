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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.auloud.player.R
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.ThemeMode

private val DetailsCoverShape = RoundedCornerShape(4.dp)
private val DetailsCardShape = RoundedCornerShape(6.dp)

private const val COVER_HEIGHT_RATIO = 1.42f
private val TABLET_BREAKPOINT = 600.dp

/**
 * Full-screen book details view styled with a compact action bar,
 * upper-left cover, title, real action strip,
 * progress summary, and expandable book metadata.
 */
@Composable
internal fun DocumentDetails(
    book: BookUiModel,
    onBack: () -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit,
    onFavorite: () -> Unit,
    onGenerate: () -> Unit
) {
    BackHandler(onBack = onBack)

    val metadata = remember(book) { documentDetailsMetadata(book) }
    var detailsExpanded by rememberSaveable(book.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        DocumentDetailsTopBar(
            bookTitle = metadata.displayTitle,
            canOpen = metadata.canOpen,
            onBack = onBack,
            onRead = onRead,
            onListen = onListen
        )
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val isWide = maxWidth >= TABLET_BREAKPOINT
            val horizontalPadding = if (isWide) 16.dp else 12.dp
            val landscape = isWide && maxWidth > maxHeight
            val coverWidth = when {
                landscape -> minOf(maxWidth * .38f, maxHeight * .65f, 420.dp)
                isWide -> (maxWidth * .60f).coerceAtMost(480.dp)
                else -> (maxWidth * .60f).coerceAtMost(260.dp)
            }
            val coverHeight = coverWidth * COVER_HEIGHT_RATIO
            val cover: @Composable () -> Unit = {
                DocumentDetailsCover(
                    book = book,
                    displayTitle = metadata.displayTitle,
                    canOpen = metadata.canOpen,
                    width = coverWidth,
                    height = coverHeight,
                    onRead = onRead,
                    modifier = Modifier.padding(horizontal = horizontalPadding)
                )
            }
            val information: @Composable () -> Unit = {
                Column(modifier = Modifier.padding(horizontal = horizontalPadding)) {
                    Text(
                        text = metadata.displayTitle,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 22.sp,
                            lineHeight = 29.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() }
                    )
                    if (metadata.author != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = metadata.author,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                DocumentActionStrip(
                    book = book,
                    metadata = metadata,
                    detailsExpanded = detailsExpanded,
                    onFavorite = onFavorite,
                    onRead = onRead,
                    onListen = onListen,
                    onGenerate = onGenerate,
                    onToggleDetails = { detailsExpanded = !detailsExpanded },
                    horizontalPadding = horizontalPadding
                )

                Spacer(Modifier.height(10.dp))

                DocumentProgressSection(
                    metadata = metadata,
                    isMissing = book.isMissing,
                    modifier = Modifier.padding(horizontal = horizontalPadding)
                )

                Spacer(Modifier.height(18.dp))

                DocumentMetadataSection(
                    metadata = metadata,
                    expanded = detailsExpanded,
                    onToggleExpanded = { detailsExpanded = !detailsExpanded },
                    modifier = Modifier.padding(horizontal = horizontalPadding)
                )
            }
            val scroll = rememberScrollState()
            if (landscape) {
                Row(Modifier.fillMaxSize().verticalScroll(scroll).padding(vertical = 16.dp)) {
                    cover()
                    Column(Modifier.weight(1f)) { information() }
                }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(top = 12.dp, bottom = 32.dp)) {
                    cover()
                    Spacer(Modifier.height(16.dp))
                    information()
                }
            }
        }
    }
}

@Composable
private fun DocumentDetailsTopBar(
    bookTitle: String,
    canOpen: Boolean,
    onBack: () -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(DetailsCardShape)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = "Return to library",
                        onClick = onBack
                    )
                    .padding(start = 4.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = BackChevronIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(26.dp)
                )
                Spacer(Modifier.width(2.dp))
                Text(
                    text = "Library",
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                val actionTint = if (canOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)
                        .clip(DetailsCardShape)
                        .clickable(
                            enabled = canOpen,
                            role = Role.Button,
                            onClickLabel = "Read $bookTitle",
                            onClick = onRead
                        )
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "READ",
                        color = actionTint,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp
                        ),
                        maxLines = 1
                    )
                }

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(20.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )

                IconButton(
                    onClick = onListen,
                    enabled = canOpen,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = SpeakerIcon,
                        contentDescription = "Listen to $bookTitle",
                        tint = actionTint,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 1.dp)
    }
}

@Composable
private fun DocumentDetailsCover(
    book: BookUiModel,
    displayTitle: String,
    canOpen: Boolean,
    width: Dp,
    height: Dp,
    onRead: () -> Unit,
    modifier: Modifier = Modifier
) {
    val coverModifier = Modifier
        .size(width = width, height = height)
        .clip(DetailsCoverShape)
        .clickable(
            enabled = canOpen,
            role = Role.Button,
            onClickLabel = "Read $displayTitle",
            onClick = onRead
        )
    val renderedPdfCover = if (book.coverPath.isNullOrBlank()) pdfCover(book) else null

    Box(modifier = modifier) {
        when {
            renderedPdfCover != null -> {
                Image(
                    bitmap = renderedPdfCover.asImageBitmap(),
                    contentDescription = null,
                    modifier = coverModifier.border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), DetailsCoverShape),
                    contentScale = ContentScale.Crop
                )
            }
            !book.coverPath.isNullOrBlank() -> {
                BookCover(book = book, modifier = coverModifier)
            }
            book.title.isNotBlank() -> {
                BookCover(book = book.copy(coverPath = null), modifier = coverModifier)
            }
            else -> {
                FallbackDocumentCover(title = displayTitle, modifier = coverModifier)
            }
        }
    }
}

@Composable
private fun FallbackDocumentCover(
    title: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.secondaryContainer, DetailsCoverShape)
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), DetailsCoverShape)
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
            AuloudIcon(
                id = R.drawable.ic_menu_book,
                contentDescription = null,
                modifier = Modifier.size(44.dp)
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DocumentActionStrip(
    book: BookUiModel,
    metadata: DocumentDetailsMetadata,
    detailsExpanded: Boolean,
    onFavorite: () -> Unit,
    onRead: () -> Unit,
    onListen: () -> Unit,
    onGenerate: () -> Unit,
    onToggleDetails: () -> Unit,
    horizontalPadding: Dp
) {
    // Align the first 24 dp icon glyph with the cover and title edge while keeping 48 dp touch targets.
    val stripStartPadding = (horizontalPadding - 12.dp).coerceAtLeast(0.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = stripStartPadding, end = horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val starTint = if (book.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        CompositionLocalProvider(LocalContentColor provides starTint) {
            IconToggleButton(
                checked = book.isFavorite,
                onCheckedChange = { onFavorite() },
                modifier = Modifier.size(48.dp)
            ) {
                AuloudIcon(
                    id = if (book.isFavorite) R.drawable.ic_voice_star_filled else R.drawable.ic_voice_star,
                    contentDescription = if (book.isFavorite) {
                        "Remove ${metadata.displayTitle} from favorites"
                    } else {
                        "Add ${metadata.displayTitle} to favorites"
                    },
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        val openTint = if (metadata.canOpen) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
        CompositionLocalProvider(LocalContentColor provides openTint) {
            IconButton(
                onClick = onRead,
                enabled = metadata.canOpen,
                modifier = Modifier.size(48.dp)
            ) {
                AuloudIcon(
                    id = R.drawable.ic_menu_book,
                    contentDescription = "Read ${metadata.displayTitle}",
                    modifier = Modifier.size(22.dp)
                )
            }
            IconButton(
                onClick = onListen,
                enabled = metadata.canOpen,
                modifier = Modifier.size(48.dp)
            ) {
                AuloudIcon(
                    id = R.drawable.ic_headphones,
                    contentDescription = "Listen to ${metadata.displayTitle}",
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        if (metadata.canGenerate) {
            val generateTint = if (book.staleChapters > 0 || book.renderJob != null) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            CompositionLocalProvider(LocalContentColor provides generateTint) {
                IconButton(
                    onClick = onGenerate,
                    modifier = Modifier.size(48.dp)
                ) {
                    AuloudIcon(
                        id = R.drawable.ic_record_voice,
                        contentDescription = metadata.generateActionLabel,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        val infoTint = if (detailsExpanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        CompositionLocalProvider(LocalContentColor provides infoTint) {
            IconButton(
                onClick = onToggleDetails,
                modifier = Modifier.size(48.dp)
            ) {
                AuloudIcon(
                    id = R.drawable.ic_info,
                    contentDescription = if (detailsExpanded) "Hide book details" else "Show book details",
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@Composable
private fun DocumentProgressSection(
    metadata: DocumentDetailsMetadata,
    isMissing: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = metadata.progressPrimary,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            ),
            color = if (isMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = metadata.progressSubtitle,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        metadata.progressFraction?.let { fraction ->
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outlineVariant
            )
        }
    }
}

@Composable
private fun DocumentMetadataSection(
    metadata: DocumentDetailsMetadata,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(DetailsCardShape)
                .semantics {
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (expanded) "Collapse file and audio details" else "Expand file and audio details",
                    onClick = onToggleExpanded
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.Top
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = metadata.metadataSummary,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = metadata.displayPath,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    AuloudIcon(
                        id = if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }

        if (expanded) {
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 1.dp)
            Spacer(Modifier.height(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                metadata.detailEntries.forEach { entry ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = entry.label,
                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = entry.value,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }
    }
}

/** Apache-2.0 Material chevron-left vector geometry (24x24). */
private val BackChevronIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DetailsBackChevron",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
        autoMirror = true
    ).path(fill = SolidColor(Color.White)) {
        moveTo(15.41f, 7.41f)
        lineTo(14f, 6f)
        lineTo(8f, 12f)
        lineTo(14f, 18f)
        lineTo(15.41f, 16.59f)
        lineTo(10.83f, 12f)
        close()
    }.build()
}

/** Apache-2.0 Material volume-up speaker vector geometry (24x24). */
private val SpeakerIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "DetailsSpeaker",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).path(fill = SolidColor(Color.White)) {
        moveTo(3f, 9f)
        verticalLineToRelative(6f)
        horizontalLineToRelative(4f)
        lineToRelative(5f, 5f)
        verticalLineTo(4f)
        lineTo(7f, 9f)
        horizontalLineTo(3f)
        close()
        moveTo(16.5f, 12f)
        curveToRelative(0f, -1.77f, -1.02f, -3.29f, -2.5f, -4.03f)
        verticalLineToRelative(8.05f)
        curveToRelative(1.48f, -0.73f, 2.5f, -2.25f, 2.5f, -4.02f)
        close()
        moveTo(14f, 3.23f)
        verticalLineToRelative(2.06f)
        curveToRelative(2.89f, 0.86f, 5f, 3.54f, 5f, 6.71f)
        curveToRelative(0f, 3.17f, -2.11f, 5.85f, -5f, 6.71f)
        verticalLineToRelative(2.06f)
        curveToRelative(4.01f, -0.91f, 7f, -4.49f, 7f, -8.77f)
        curveToRelative(0f, -4.28f, -2.99f, -7.86f, -7f, -8.77f)
        close()
    }.build()
}

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
private fun DocumentDetailsPhonePreview() = AuloudTheme(ThemeMode.Dark) {
    DocumentDetails(
        book = BookUiModel(
            id = "sample-book-1",
            title = "Hands-On Machine Learning with Scikit-Learn and PyTorch",
            author = "Aurelien Geron",
            coverPath = null,
            durationMs = 0L,
            progressFraction = null,
            isMissing = false,
            bundleDir = "/storage/emulated/0/Auloud/hands-on-ml",
            renderState = "none",
            isFavorite = false,
            lastOpenedAt = 1_797_934_380_000L,
            progressChapterIndex = 0,
            progressSentenceSid = 14
        ),
        onBack = {},
        onRead = {},
        onListen = {},
        onFavorite = {},
        onGenerate = {}
    )
}

@Preview(showBackground = true, widthDp = 800, heightDp = 1280)
@Composable
private fun DocumentDetailsTabletPreview() = AuloudTheme(ThemeMode.Dark) {
    DocumentDetails(
        book = BookUiModel(
            id = "sample-book-2",
            title = "The Left Hand of Darkness",
            author = "Ursula K. Le Guin",
            coverPath = null,
            durationMs = 30_600_000L,
            progressFraction = 0.34f,
            isMissing = false,
            bundleDir = "content://com.android.externalstorage.documents/tree/primary%3AAuloud|left-hand-of-darkness",
            renderState = "complete",
            isFavorite = true,
            lastOpenedAt = 1_797_934_380_000L,
            progressChapterIndex = 5,
            progressPositionMs = 10_404_000L
        ),
        onBack = {},
        onRead = {},
        onListen = {},
        onFavorite = {},
        onGenerate = {}
    )
}
