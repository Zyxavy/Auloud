package app.auloud.player.library

import app.auloud.player.render.staleChipText
import app.auloud.player.ui.bookStatusOf
import app.auloud.player.ui.renderJobLine
import java.util.Locale

/** Compact two-column tablet shelf from 600 dp; single-column shelf on phones. */
internal fun shelfColumnsFor(widthDp: Int): Int =
    if (widthDp >= GRID_BREAKPOINT_DP) 2 else 1

/** Case-insensitive client-side search across visible library books by title or author. */
internal fun filterBooksByQuery(books: List<BookUiModel>, query: String): List<BookUiModel> {
    val needle = query.trim().lowercase(Locale.US)
    if (needle.isEmpty()) return books
    return books.filter { book ->
        book.title.lowercase(Locale.US).contains(needle) ||
            (book.author?.lowercase(Locale.US)?.contains(needle) == true)
    }
}

/** Formats audio duration concisely for card metadata without java.time (API 24 safe). */
internal fun formatCompactDuration(durationMs: Long): String? {
    if (durationMs <= 0L) return null
    val totalMinutes = durationMs / 60_000L
    if (totalMinutes < 1L) return "<1m"
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when {
        hours <= 0L -> "${minutes}m"
        minutes == 0L -> "${hours}h"
        else -> "${hours}h ${minutes}m"
    }
}

/** Primary muted metadata line on a shelf card (author/format, status, or duration). */
internal fun buildShelfMetadataLine(book: BookUiModel, onAir: Boolean): String {
    val parts = mutableListOf<String>()
    val author = book.author?.trim()?.takeIf { it.isNotEmpty() }
    if (author != null) {
        parts += author
    } else if (book.pdfCoverSource != null) {
        parts += "PDF"
    }
    if (!onAir) {
        bookStatusOf(book.renderState, book.renderJob, book.isMissing)?.label?.let { parts += it }
    }
    formatCompactDuration(book.durationMs)?.let { parts += it }
    return parts.joinToString(" · ")
}

/** Secondary line for missing warning, active render job, stale chapters, or saved progress. */
internal fun buildShelfSecondaryLine(book: BookUiModel): String? {
    if (book.isMissing) return "Unavailable - folder not found"
    val parts = listOfNotNull(
        renderJobLine(book.renderJob),
        staleChipText(book.staleChapters),
        libraryProgressText(book)
    )
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
