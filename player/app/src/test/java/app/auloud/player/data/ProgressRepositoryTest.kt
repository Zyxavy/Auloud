package app.auloud.player.data

import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * WP4: [RoomProgressRepository] logic on plain JVM via a fake DAO (no
 * Robolectric): save/load round-trip keyed by manifest `id`, overwrite,
 * unknown book, argument guards.
 */
class ProgressRepositoryTest {

    private var clockMs = 5_000L
    private lateinit var dao: FakeProgressDao
    private lateinit var repo: ProgressRepository

    @Before
    fun setUp() {
        dao = FakeProgressDao()
        repo = RoomProgressRepository(dao, now = { clockMs })
    }

    @Test
    fun previewHandoffCannotReplacePlaybackThatAdvancedDuringAlignment() = runBlocking {
        val preview = ProgressEntity("book", 1, 0L, 0L, 2)
        assertTrue(repo.saveIfUnchanged(null, preview).getOrThrow())
        val before = repo.load("book").getOrThrow()
        repo.save("book", 1, 0L, 7).getOrThrow()
        assertEquals(false, repo.saveIfUnchanged(before, preview).getOrThrow())
        assertEquals(false, repo.saveIfUnchanged(null, preview).getOrThrow())
        assertEquals(7, repo.load("book").getOrThrow()?.sentenceSid)
    }

    @Test
    fun save_load_roundTripsChapterAndPosition() = runBlocking {
        repo.save("book-1", 2, 61_000L).getOrThrow()

        val loaded = repo.load("book-1").getOrThrow()

        assertEquals("book-1", loaded?.bookId)
        assertEquals(2, loaded?.chapterIndex)
        assertEquals(61_000L, loaded?.positionMs)
        assertEquals(5_000L, loaded?.updatedAt)
    }

    @Test
    fun load_unknownBook_returnsNullSuccess() = runBlocking {
        val loaded = repo.load("never-saved").getOrThrow()

        assertNull(loaded)
    }

    @Test
    fun save_overwritesPreviousPosition() = runBlocking {
        repo.save("book-1", 1, 1_000L).getOrThrow()
        clockMs = 6_000L
        repo.save("book-1", 2, 61_000L).getOrThrow()

        val loaded = repo.load("book-1").getOrThrow()

        assertEquals(2, loaded?.chapterIndex)
        assertEquals(61_000L, loaded?.positionMs)
        assertEquals(6_000L, loaded?.updatedAt)
    }

    @Test
    fun save_isScopedPerBookId() = runBlocking {
        repo.save("book-1", 1, 1_000L).getOrThrow()
        repo.save("book-2", 3, 2_000L).getOrThrow()

        assertEquals(1, repo.load("book-1").getOrThrow()?.chapterIndex)
        assertEquals(3, repo.load("book-2").getOrThrow()?.chapterIndex)
    }

    @Test(expected = IllegalArgumentException::class)
    fun save_negativeChapter_throws() {
        runBlocking { repo.save("book-1", -1, 0L) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun save_negativePosition_throws() {
        runBlocking { repo.save("book-1", 0, -1L) }
    }

    @Test
    fun daoFailure_surfacesAsDataErrorLocal() = runBlocking {
        dao.fail = true

        val result = repo.load("book-1")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is DataError.Local)
    }

    @Test
    fun save_withSid_load_roundTripsSid() = runBlocking {
        repo.save("book-9", 1, 0L, sentenceSid = 3).getOrThrow()

        val loaded = repo.load("book-9").getOrThrow()

        assertEquals("book-9", loaded?.bookId)
        assertEquals(1, loaded?.chapterIndex)
        assertEquals(0L, loaded?.positionMs)
        assertEquals(3, loaded?.sentenceSid)
    }

    @Test
    fun save_withoutSid_clearsPreviousSid() = runBlocking {
        repo.save("book-9", 1, 0L, sentenceSid = 3).getOrThrow()
        repo.save("book-9", 1, 61_000L).getOrThrow()

        val loaded = repo.load("book-9").getOrThrow()

        assertEquals(61_000L, loaded?.positionMs)
        assertNull(loaded?.sentenceSid)
    }

    @Test(expected = IllegalArgumentException::class)
    fun save_zeroSid_throws() {
        runBlocking { repo.save("book-9", 0, 0L, sentenceSid = 0) }
    }

    @Test
    fun delete_removesSavedPosition() = runBlocking {        repo.save("book-1", 2, 61_000L).getOrThrow()

        repo.delete("book-1").getOrThrow()

        assertNull(repo.load("book-1").getOrThrow())
    }

    @Test
    fun delete_unknownBook_stillSucceeds() = runBlocking {
        repo.delete("never-saved").getOrThrow()

        assertNull(repo.load("never-saved").getOrThrow())
    }

    @Test
    fun observeAll_mapsEveryRowByBookId_keepingSentenceSid() = runBlocking {
        repo.save("book-1", 1, 1_000L).getOrThrow()
        repo.save("book-2", 3, 0L, sentenceSid = 7).getOrThrow()

        val all = repo.observeAll().first()

        assertEquals(setOf("book-1", "book-2"), all.keys)
        assertEquals(1_000L, all.getValue("book-1").positionMs)
        assertNull(all.getValue("book-1").sentenceSid)
        assertEquals(0L, all.getValue("book-2").positionMs)
        assertEquals(7, all.getValue("book-2").sentenceSid)
    }

    @Test
    fun observeAll_empty_returnsEmptyMap() = runBlocking {
        assertTrue(repo.observeAll().first().isEmpty())
    }

    @Test
    fun observeAll_daoFailure_surfacesAsDataErrorLocal() = runBlocking {
        dao.fail = true

        val result = runCatching { repo.observeAll().first() }

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is DataError.Local)
    }

    @Test
    fun failingStore_everySaveFails() = runBlocking {
        dao.fail = true

        // FP2: a stuck store fails every write (nothing caches success),
        // so the service throttle stays armed and keeps retrying.
        assertTrue(repo.save("book-1", 1, 1_000L).isFailure)
        assertTrue(repo.save("book-1", 1, 1_000L).isFailure)
    }

    /** In-memory [ProgressDao] with an injectable failure for the error-boundary test. */
    private class FakeProgressDao : ProgressDao {
        private val rows = mutableMapOf<String, ProgressEntity>()
        var fail = false

        override suspend fun load(bookId: String): ProgressEntity? {
            if (fail) throw IOException("fake db failure")
            return rows[bookId]
        }

        override fun observeAll() = flow {
            if (fail) throw IOException("fake db failure")
            emit(rows.values.toList())
        }

        override suspend fun upsert(progress: ProgressEntity) {
            if (fail) throw IOException("fake db failure")
            rows[progress.bookId] = progress
        }

        override suspend fun deleteById(bookId: String) {
            if (fail) throw IOException("fake db failure")
            rows.remove(bookId)
        }
    }
}
