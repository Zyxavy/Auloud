package app.auloud.player.library

import app.auloud.player.reader.ReaderMode
import java.util.Locale

/** WP26 (PDF7 #90): library collection views shared by list and grid layouts. */
enum class LibraryFilter(val label: String) {
    All("All"),
    Recent("Recent"),
    Favorites("Favorites")
}

/**
 * Filters and orders library books for [filter].
 *
 * - [LibraryFilter.All] keeps the existing library order.
 * - [LibraryFilter.Recent] keeps books with saved progress, newest first,
 *   with deterministic title/id tie-breaking.
 * - [LibraryFilter.Favorites] keeps favorited books in library order.
 *   When [favoriteIds] is supplied it takes precedence over [BookUiModel.isFavorite].
 */
fun filterLibraryBooks(
    books: List<BookUiModel>,
    filter: LibraryFilter,
    favoriteIds: Set<String>? = null
): List<BookUiModel> = when (filter) {
    LibraryFilter.All -> books
    LibraryFilter.Recent -> books
        .filter { it.lastOpenedAt != null }
        .sortedWith(
            compareByDescending<BookUiModel> { it.lastOpenedAt ?: Long.MIN_VALUE }
                .thenBy { it.title.lowercase(Locale.US) }
                .thenBy { it.id }
        )
    LibraryFilter.Favorites -> books.filter { book ->
        if (favoriteIds != null) book.id in favoriteIds else book.isFavorite
    }
}

/** Explicit Read/Listen actions are available whenever the book folder is present. */
fun canOpenBook(book: BookUiModel): Boolean = !book.isMissing

/**
 * Generate audiobook is available for eligible unrendered (`none`) or
 * partially rendered (`partial`) books whose folder is present.
 */
fun canGenerateAudiobook(book: BookUiModel): Boolean =
    !book.isMissing && (book.renderState == "none" || book.renderState == "partial")

/**
 * Concise progress label for a library card or row, covering both timed
 * playback positions and streaming sentence positions (where [BookUiModel.progressFraction]
 * is null). Returns null when the book is missing or has no saved progress.
 */
fun libraryProgressText(book: BookUiModel): String? {
    if (book.isMissing) return null
    val chapterIndex = book.progressChapterIndex ?: return null
    if (chapterIndex < 0) return null
    val chapterNumber = chapterIndex + 1
    val sid = book.progressSentenceSid?.takeIf { it > 0 }
    val positionMs = book.progressPositionMs ?: 0L
    if (sid != null && positionMs <= 0L) {
        return "Ch $chapterNumber · Sentence $sid"
    }
    val fraction = book.progressFraction
    if (fraction != null && book.durationMs > 0L) {
        val percent = (fraction * 100f).toInt().coerceIn(0, 100)
        return "Ch $chapterNumber · $percent%"
    }
    if (sid != null) {
        return "Ch $chapterNumber · Sentence $sid"
    }
    return "Ch $chapterNumber"
}

/** Supporting line for the Continue banner, including streaming sentence or timed percentage. */
internal fun continueSupportingText(recent: ContinueBook, mode: ReaderMode): String {
    val action = when (mode) {
        ReaderMode.Read -> "Read or listen live"
        ReaderMode.Listen -> "Listen"
        ReaderMode.ReadListen -> "Read along"
    }
    val chapter = "Chapter ${recent.chapterIndex + 1}"
    val sid = recent.sentenceSid?.takeIf { it > 0 }
    val fraction = recent.book.progressFraction
    return when {
        sid != null -> "$chapter · Sentence $sid · $action"
        fraction != null && recent.book.durationMs > 0L -> {
            val percent = (fraction * 100f).toInt().coerceIn(0, 100)
            "$chapter · $percent% · $action"
        }
        else -> "$chapter · $action"
    }
}

/** Headline and body for an empty filtered library view (when the library itself has books). */
internal fun libraryFilterEmptyCopy(filter: LibraryFilter): Pair<String, String> = when (filter) {
    LibraryFilter.Recent ->
        "No recent books yet" to "Open a book to read or listen and it will appear here."
    LibraryFilter.Favorites ->
        "No favorites yet" to "Star a book to keep it handy here."
    LibraryFilter.All ->
        "No books found" to "Add a book to get started."
}
