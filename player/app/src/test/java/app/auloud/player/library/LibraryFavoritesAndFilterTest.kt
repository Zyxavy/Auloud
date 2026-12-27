package app.auloud.player.library

import app.auloud.player.reader.ReaderMode
import app.auloud.player.storage.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP26 (PDF7 #90): plain-JVM unit tests for persistent library favorites,
 * collection filters (All, Recent, Favorites), progress formatting (including
 * streaming sentence positions), and action eligibility.
 */
class LibraryFavoritesAndFilterTest {

    @Test
    fun prefsStore_persistsAcrossInstances_andIsolatesStableBookIds() {
        val prefs = FakeSharedPreferences()
        val first = PrefsLibraryFavoritesStore(prefs)
        val scribeId = "8f0c6c1e-3a8f-4c6e-9d54-0b6a3f1a2b77"
        val rangeId = "1a2b3c4d-0000-5000-8000-000000000001"
        val deviceId = "d82207f2-850a-5c9a-9d4e-1b2c3d4e5f60"

        assertTrue(first.favoriteIds().isEmpty())
        assertEquals(setOf(deviceId), first.setFavorite(deviceId, true))
        assertTrue(first.isFavorite(deviceId))
        assertFalse(first.isFavorite(scribeId))
        assertFalse(first.isFavorite(rangeId))

        // Blank IDs are ignored.
        assertEquals(setOf(deviceId), first.setFavorite("   ", true))
        assertEquals(setOf(deviceId), first.toggleFavorite(""))

        // Fresh store on the same SharedPreferences simulates process restart.
        val reopened = PrefsLibraryFavoritesStore(prefs)
        assertEquals(setOf(deviceId), reopened.favoriteIds())
        assertTrue(reopened.isFavorite(deviceId))

        assertEquals(setOf(deviceId, scribeId), reopened.toggleFavorite(scribeId))
        assertEquals(setOf(scribeId), reopened.toggleFavorite(deviceId))

        val third = PrefsLibraryFavoritesStore(prefs)
        assertEquals(setOf(scribeId), third.favoriteIds())
        assertFalse(third.isFavorite(deviceId))
        assertTrue(third.isFavorite(scribeId))
    }

    @Test
    fun inMemoryStore_togglesAndIgnoresBlanks() {
        val store = InMemoryLibraryFavoritesStore(setOf("book-1", " "))
        assertEquals(setOf("book-1"), store.favoriteIds())
        assertEquals(setOf("book-1", "book-2"), store.toggleFavorite("book-2"))
        assertEquals(setOf("book-2"), store.toggleFavorite("book-1"))
        assertEquals(setOf("book-2"), store.setFavorite("", true))
        assertFalse(store.isFavorite("book-1"))
        assertTrue(store.isFavorite("book-2"))
    }

    @Test
    fun filterLibraryBooks_supportsAllRecentAndFavorites() {
        val a = book(id = "a", title = "Alpha", isFavorite = false, lastOpenedAt = 100L)
        val b = book(id = "b", title = "Beta", isFavorite = true, lastOpenedAt = null)
        val c = book(id = "c", title = "Gamma", isFavorite = true, lastOpenedAt = 300L)
        val d = book(id = "d", title = "Delta", isFavorite = false, lastOpenedAt = 0L)
        val e = book(id = "e", title = "aardvark", isFavorite = false, lastOpenedAt = 100L)
        val all = listOf(a, b, c, d, e)

        assertEquals(all, filterLibraryBooks(all, LibraryFilter.All))

        // Recent excludes unopened (lastOpenedAt == null), includes 0L, newest first, title tie-break.
        assertEquals(
            listOf("c", "e", "a", "d"),
            filterLibraryBooks(all, LibraryFilter.Recent).map { it.id }
        )

        // Favorites preserves library order.
        assertEquals(
            listOf("b", "c"),
            filterLibraryBooks(all, LibraryFilter.Favorites).map { it.id }
        )

        // Explicit favoriteIds overrides BookUiModel.isFavorite.
        assertEquals(
            listOf("a", "d"),
            filterLibraryBooks(all, LibraryFilter.Favorites, setOf("a", "d")).map { it.id }
        )
    }

    @Test
    fun actionEligibility_matchesRenderStateAndMissingFlag() {
        val none = book(id = "1", renderState = "none")
        val partial = book(id = "2", renderState = "partial")
        val complete = book(id = "3", renderState = "complete")
        val legacy = book(id = "4", renderState = null)
        val unknown = book(id = "5", renderState = "other")
        val missingNone = book(id = "6", renderState = "none", isMissing = true)
        val missingPartial = book(id = "7", renderState = "partial", isMissing = true)

        assertTrue(canOpenBook(none))
        assertTrue(canGenerateAudiobook(none))

        assertTrue(canOpenBook(partial))
        assertTrue(canGenerateAudiobook(partial))

        assertTrue(canOpenBook(complete))
        assertFalse(canGenerateAudiobook(complete))

        assertTrue(canOpenBook(legacy))
        assertFalse(canGenerateAudiobook(legacy))

        assertTrue(canOpenBook(unknown))
        assertFalse(canGenerateAudiobook(unknown))

        assertFalse(canOpenBook(missingNone))
        assertFalse(canGenerateAudiobook(missingNone))
        assertFalse(canOpenBook(missingPartial))
        assertFalse(canGenerateAudiobook(missingPartial))
    }

    @Test
    fun libraryProgressText_formatsTimedAndStreamingPositions() {
        val unopened = book(id = "unopened", durationMs = 1_000L, progressFraction = 0f)
        assertNull(libraryProgressText(unopened))

        val missing = book(
            id = "missing",
            isMissing = true,
            durationMs = 1_000L,
            progressFraction = 0.5f,
            progressChapterIndex = 1,
            progressPositionMs = 500L
        )
        assertNull(libraryProgressText(missing))

        val timed = book(
            id = "timed",
            durationMs = 1_000L,
            progressFraction = 0.25f,
            progressChapterIndex = 1,
            progressPositionMs = 250L
        )
        assertEquals("Ch 2 · 25%", libraryProgressText(timed))

        val streaming = book(
            id = "stream",
            durationMs = 0L,
            progressFraction = null,
            renderState = "none",
            progressChapterIndex = 2,
            progressSentenceSid = 14,
            progressPositionMs = 0L
        )
        assertEquals("Ch 3 · Sentence 14", libraryProgressText(streaming))

        val partialStreaming = book(
            id = "partial-stream",
            durationMs = 1_000L,
            progressFraction = null,
            renderState = "partial",
            progressChapterIndex = 0,
            progressSentenceSid = 7,
            progressPositionMs = 0L
        )
        assertEquals("Ch 1 · Sentence 7", libraryProgressText(partialStreaming))

        val chapterOnly = book(
            id = "ch-only",
            durationMs = 0L,
            progressFraction = 0f,
            progressChapterIndex = 3,
            progressSentenceSid = 0,
            progressPositionMs = 0L
        )
        assertEquals("Ch 4", libraryProgressText(chapterOnly))

        val negativeChapter = book(
            id = "bad",
            durationMs = 1_000L,
            progressFraction = 0.1f,
            progressChapterIndex = -1,
            progressPositionMs = 100L
        )
        assertNull(libraryProgressText(negativeChapter))
    }

    @Test
    fun continueSupportingText_includesStreamingSentenceOrTimedPercent() {
        val streamBook = book(id = "s", durationMs = 0L, progressFraction = null, renderState = "none")
        assertEquals(
            "Chapter 2 · Sentence 9 · Read or listen live",
            continueSupportingText(ContinueBook(streamBook, chapterIndex = 1, sentenceSid = 9), ReaderMode.Read)
        )

        val timedBook = book(id = "t", durationMs = 2_000L, progressFraction = 0.5f, renderState = "complete")
        assertEquals(
            "Chapter 1 · 50% · Listen",
            continueSupportingText(ContinueBook(timedBook, chapterIndex = 0, sentenceSid = null), ReaderMode.Listen)
        )

        val zeroDuration = book(id = "z", durationMs = 0L, progressFraction = 0f, renderState = "none")
        assertEquals(
            "Chapter 3 · Read along",
            continueSupportingText(ContinueBook(zeroDuration, chapterIndex = 2, sentenceSid = null), ReaderMode.ReadListen)
        )
    }

    @Test
    fun filterEmptyCopy_providesMessagesForEveryFilter() {
        for (filter in LibraryFilter.entries) {
            val (headline, body) = libraryFilterEmptyCopy(filter)
            assertTrue(headline.isNotBlank())
            assertTrue(body.isNotBlank())
        }
    }

    private fun book(
        id: String,
        title: String = "Book $id",
        durationMs: Long = 1_000L,
        progressFraction: Float? = 0f,
        isMissing: Boolean = false,
        renderState: String? = "complete",
        isFavorite: Boolean = false,
        lastOpenedAt: Long? = null,
        progressChapterIndex: Int? = null,
        progressSentenceSid: Int? = null,
        progressPositionMs: Long? = null
    ) = BookUiModel(
        id = id,
        title = title,
        author = "A. Author",
        coverPath = null,
        durationMs = durationMs,
        progressFraction = progressFraction,
        isMissing = isMissing,
        bundleDir = "/books/$id",
        renderState = renderState,
        isFavorite = isFavorite,
        lastOpenedAt = lastOpenedAt,
        progressChapterIndex = progressChapterIndex,
        progressSentenceSid = progressSentenceSid,
        progressPositionMs = progressPositionMs
    )
}
