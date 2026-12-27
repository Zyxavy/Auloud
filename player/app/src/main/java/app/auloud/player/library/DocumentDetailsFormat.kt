package app.auloud.player.library

import app.auloud.player.render.staleChipText
import app.auloud.player.storage.WatchFolders
import app.auloud.player.ui.bookStatusOf
import app.auloud.player.ui.renderJobLine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** One label-value metadata entry shown when the details block is expanded. */
internal data class DocumentDetailEntry(
    val label: String,
    val value: String
)

/**
 * Pure presentation model for [DocumentDetails], derived solely from real
 * [BookUiModel] fields. Kept Android-free and API-24 safe (no `java.time`).
 */
internal data class DocumentDetailsMetadata(
    val displayTitle: String,
    val author: String?,
    val canOpen: Boolean,
    val canGenerate: Boolean,
    val generateActionLabel: String,
    val progressPrimary: String,
    val progressSubtitle: String,
    val progressFraction: Float?,
    val metadataSummary: String,
    val displayPath: String,
    val detailEntries: List<DocumentDetailEntry>
)

/** True when opening audio generation or voice-update options applies to [book]. */
internal fun canTriggerAudioGeneration(book: BookUiModel): Boolean =
    canGenerateAudiobook(book) || (!book.isMissing && book.staleChapters > 0)

/** Formats a positive millisecond duration as compact hours and minutes (e.g. `2h 15m`, `45m`, `< 1m`). */
internal fun formatDetailsDuration(durationMs: Long): String {
    if (durationMs <= 0L) return "0m"
    val totalSeconds = durationMs / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    return when {
        hours > 0L && minutes > 0L -> "${hours}h ${minutes}m"
        hours > 0L -> "${hours}h"
        minutes > 0L -> "${minutes}m"
        else -> "< 1m"
    }
}

/** Formats an epoch millisecond timestamp using API-24-safe [SimpleDateFormat]. */
internal fun formatLastOpened(epochMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
    val formatter = SimpleDateFormat("MMMM d, yyyy 'at' h:mm a", Locale.US)
    formatter.timeZone = timeZone
    return formatter.format(Date(epochMs))
}

internal fun documentDetailsMetadata(
    book: BookUiModel,
    timeZone: TimeZone = TimeZone.getDefault()
): DocumentDetailsMetadata {
    val displayTitle = book.title.trim().ifBlank { "Untitled book" }
    val author = book.author?.trim()?.takeIf { it.isNotBlank() }
    val canOpen = canOpenBook(book)
    val canGenerate = canTriggerAudioGeneration(book)
    val status = bookStatusOf(book.renderState, book.renderJob, book.isMissing)
    val jobLine = renderJobLine(book.renderJob)
    val staleLine = staleChipText(book.staleChapters)
    val displayPath = WatchFolders.sanitizeUiText(WatchFolders.displayPath(book.bundleDir))
        .ifBlank { "Books folder" }

    val progress = buildProgressLines(book, timeZone)
    val isPdf = !book.pdfCoverSource.isNullOrBlank()
    val summaryParts = buildList {
        if (isPdf) add("PDF")
        when {
            book.isMissing -> add("Folder missing")
            status != null -> add(status.label)
            book.durationMs > 0L -> add("Audiobook")
            !isPdf -> add("Book")
            else -> Unit
        }
        if (!book.isMissing && book.durationMs > 0L) {
            add(formatDetailsDuration(book.durationMs))
        } else if (!book.isMissing && book.renderState == "none" && jobLine == null) {
            add("Text only")
        }
        if (!book.isMissing && jobLine != null) add(jobLine)
        if (!book.isMissing && staleLine != null) add(staleLine)
    }

    val generateActionLabel = when {
        book.staleChapters > 0 -> "Update audiobook audio"
        jobLine != null -> "Audio progress"
        book.renderState == "partial" -> "Finish audiobook"
        else -> "Generate audiobook"
    }


    val audioStatusDetail = buildList {
        when {
            book.isMissing -> add("Unavailable (folder not found)")
            status != null -> add(status.label)
            book.durationMs > 0L -> add("Recorded audiobook")
            else -> add("Ready")
        }
        if (!book.isMissing && jobLine != null) add(jobLine)
        if (!book.isMissing && staleLine != null) add(staleLine)
    }.joinToString(", ")

    val savedPlaceDetail = buildSavedPlaceDetail(book)
    val detailEntries = buildList {
        add(DocumentDetailEntry("Author", author ?: "Unknown author"))
        add(DocumentDetailEntry("Audio", audioStatusDetail))
        if (book.durationMs > 0L) {
            add(DocumentDetailEntry("Duration", formatDetailsDuration(book.durationMs)))
        }
        add(DocumentDetailEntry("Saved place", savedPlaceDetail))
        add(DocumentDetailEntry("Favorites", if (book.isFavorite) "In favorites" else "Not in favorites"))
        add(DocumentDetailEntry("Location", displayPath))
        add(DocumentDetailEntry("Book ID", book.id))
    }

    return DocumentDetailsMetadata(
        displayTitle = displayTitle,
        author = author,
        canOpen = canOpen,
        canGenerate = canGenerate,
        generateActionLabel = generateActionLabel,
        progressPrimary = progress.primary,
        progressSubtitle = progress.subtitle,
        progressFraction = progress.fraction,
        metadataSummary = summaryParts.joinToString(", "),
        displayPath = displayPath,
        detailEntries = detailEntries
    )
}

private data class ProgressCopy(
    val primary: String,
    val subtitle: String,
    val fraction: Float?
)

private fun buildProgressLines(book: BookUiModel, timeZone: TimeZone): ProgressCopy {
    if (book.isMissing) {
        return ProgressCopy(
            primary = "Unavailable - folder not found",
            subtitle = "Restore the book folder and rescan the library",
            fraction = null
        )
    }

    val chapterIndex = book.progressChapterIndex?.takeIf { it >= 0 }
    val sid = book.progressSentenceSid?.takeIf { it > 0 }
    val posMs = book.progressPositionMs?.coerceAtLeast(0L) ?: 0L
    val fraction = book.progressFraction?.takeIf { book.durationMs > 0L }?.coerceIn(0f, 1f)
    val timeText = book.lastOpenedAt?.let { formatLastOpened(it, timeZone) }

    if (chapterIndex == null && timeText == null) {
        val primary = if (fraction != null) "0%, not opened yet" else "Not opened yet"
        return ProgressCopy(
            primary = primary,
            subtitle = "Current place and last read time",
            fraction = fraction
        )
    }

    val isStreamOnly = sid != null && (posMs <= 0L || fraction == null)
    val placeSummary = when {
        isStreamOnly && chapterIndex != null -> "Chapter ${chapterIndex + 1}, sentence $sid"
        isStreamOnly -> "Sentence $sid"
        fraction != null -> "${(fraction * 100f).toInt().coerceIn(0, 100)}%"
        chapterIndex != null -> "Chapter ${chapterIndex + 1}"
        else -> "In progress"
    }

    val primary = if (timeText != null) "$placeSummary, $timeText" else placeSummary
    val subtitle = when {
        !isStreamOnly && chapterIndex != null && posMs > 0L && book.durationMs > 0L ->
            "Chapter ${chapterIndex + 1}, ${formatDetailsDuration(posMs)} of ${formatDetailsDuration(book.durationMs)}"
        !isStreamOnly && chapterIndex != null ->
            "Chapter ${chapterIndex + 1} - current bookmark and last read time"
        else ->
            "Current bookmark and last read time"
    }

    return ProgressCopy(
        primary = primary,
        subtitle = subtitle,
        fraction = if (isStreamOnly) null else fraction
    )
}

private fun buildSavedPlaceDetail(book: BookUiModel): String {
    if (book.isMissing) return "Unavailable"
    val chapterIndex = book.progressChapterIndex?.takeIf { it >= 0 }
    val sid = book.progressSentenceSid?.takeIf { it > 0 }
    val posMs = book.progressPositionMs?.coerceAtLeast(0L) ?: 0L
    val fraction = book.progressFraction?.takeIf { book.durationMs > 0L }?.coerceIn(0f, 1f)
    return when {
        chapterIndex == null && book.lastOpenedAt == null -> "Not started"
        sid != null && (posMs <= 0L || fraction == null) && chapterIndex != null ->
            "Chapter ${chapterIndex + 1}, sentence $sid"
        chapterIndex != null && fraction != null ->
            "Chapter ${chapterIndex + 1} (${(fraction * 100f).toInt().coerceIn(0, 100)}%)"
        chapterIndex != null -> "Chapter ${chapterIndex + 1}"
        fraction != null -> "${(fraction * 100f).toInt().coerceIn(0, 100)}%"
        else -> "Started"
    }
}
