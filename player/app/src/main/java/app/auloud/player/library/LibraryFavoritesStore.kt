package app.auloud.player.library

import android.content.Context
import android.content.SharedPreferences

/**
 * WP26 (PDF7 #90): persistent book favorites keyed by stable manifest book ID.
 * Keeps Scribe bundles, range bundles, and on-device books distinct without
 * changing the Room database schema.
 *
 * API 24 safe: `SharedPreferences` only.
 */
interface LibraryFavoritesStore {
    fun favoriteIds(): Set<String>
    fun isFavorite(bookId: String): Boolean = bookId in favoriteIds()
    fun setFavorite(bookId: String, favorite: Boolean): Set<String>
    fun toggleFavorite(bookId: String): Set<String> = setFavorite(bookId, !isFavorite(bookId))
}

/** In-memory store for JVM tests and callers without local prefs wiring. */
class InMemoryLibraryFavoritesStore(
    initial: Set<String> = emptySet()
) : LibraryFavoritesStore {
    private val ids = initial.filterTo(mutableSetOf()) { it.isNotBlank() }

    @Synchronized
    override fun favoriteIds(): Set<String> = ids.toSet()

    @Synchronized
    override fun isFavorite(bookId: String): Boolean = bookId in ids

    @Synchronized
    override fun setFavorite(bookId: String, favorite: Boolean): Set<String> {
        if (bookId.isBlank()) return ids.toSet()
        if (favorite) ids.add(bookId) else ids.remove(bookId)
        return ids.toSet()
    }

    @Synchronized
    override fun toggleFavorite(bookId: String): Set<String> {
        if (bookId.isBlank()) return ids.toSet()
        if (!ids.add(bookId)) ids.remove(bookId)
        return ids.toSet()
    }
}

/**
 * Local `SharedPreferences` store sharing the app's `auloud_settings` file
 * under its own key (`library_favorite_books`), matching `PrefsTtsStore` and
 * `PrefsReaderModeStore`. Writes a fresh `HashSet` copy on every update so
 * Android's `getStringSet` cache never drops changes on API 24+.
 */
class PrefsLibraryFavoritesStore(
    private val prefs: SharedPreferences
) : LibraryFavoritesStore {

    override fun favoriteIds(): Set<String> = synchronized(prefs) {
        readLocked()
    }

    override fun isFavorite(bookId: String): Boolean = synchronized(prefs) {
        bookId.isNotBlank() && bookId in readLocked()
    }

    override fun setFavorite(bookId: String, favorite: Boolean): Set<String> = synchronized(prefs) {
        val current = readLocked()
        if (bookId.isBlank()) return@synchronized current
        val updated = if (favorite) current + bookId else current - bookId
        if (updated != current) {
            prefs.edit().putStringSet(KEY_FAVORITE_BOOKS, HashSet(updated)).apply()
        }
        updated
    }

    override fun toggleFavorite(bookId: String): Set<String> = synchronized(prefs) {
        val current = readLocked()
        if (bookId.isBlank()) return@synchronized current
        val updated = if (bookId in current) current - bookId else current + bookId
        prefs.edit().putStringSet(KEY_FAVORITE_BOOKS, HashSet(updated)).apply()
        updated
    }

    private fun readLocked(): Set<String> =
        prefs.getStringSet(KEY_FAVORITE_BOOKS, emptySet())
            .orEmpty()
            .filterTo(mutableSetOf()) { it.isNotBlank() }
            .toSet()

    companion object {
        const val PREFS_NAME = "auloud_settings"
        const val KEY_FAVORITE_BOOKS = "library_favorite_books"

        fun fromContext(context: Context): PrefsLibraryFavoritesStore {
            val appContext = context.applicationContext ?: context
            return PrefsLibraryFavoritesStore(
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
        }
    }
}
