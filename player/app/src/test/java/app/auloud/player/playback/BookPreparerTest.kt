package app.auloud.player.playback

import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressEntity
import app.auloud.player.data.ProgressRepository
import app.auloud.player.storage.BundleStorage
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The IO half of a load, on the unrendered-golden fixture (no audio, so no Android types). */
class BookPreparerTest {

    private fun fixtureDir(): File {
        var cur: File? = File(System.getProperty("user.dir") ?: ".")
        while (cur != null) {
            val candidate = File(cur, "spec/fixtures/unrendered-golden")
            if (candidate.isDirectory) return candidate
            cur = cur.parentFile
        }
        error("fixture spec/fixtures/unrendered-golden not found")
    }

    private val dir = fixtureDir()
    private val storage = mockk<BundleStorage> {
        every { readText(any()) } answers { File(firstArg<String>()).readText() }
        every { sizeBytes(any()) } answers { File(firstArg<String>()).length() }
    }
    private val library = mockk<LibraryRepository>()
    private val progress = mockk<ProgressRepository>()
    private val preparer = BookPreparer(storage, library, progress)

    private fun book(id: String) = mockk<BookEntity> {
        every { bundlePath } returns dir.path
        every { coverPath } returns null
    }

    @Test
    fun anUnknownBookFails() = runTest {
        coEvery { library.book("nope") } returns null
        val failure = runCatching { preparer.prepare("nope") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun anUnrenderedBookCarriesTheSavedSpotAndNoMedia() = runTest {
        coEvery { library.book("b") } returns book("b")
        coEvery { progress.load("b") } returns Result.success(
            mockk<ProgressEntity> {
                every { chapterIndex } returns 1
                every { sentenceSid } returns 4
                every { positionMs } returns 0L
            }
        )
        val prepared = preparer.prepare("b")
        assertTrue(prepared.mediaItems.isEmpty())
        assertEquals(2, prepared.manifest.chapters.size)
        assertEquals(dir.path, prepared.bundlePath)
        assertEquals(1, prepared.savedChapter)
        assertEquals(4, prepared.savedSid)
    }

    @Test
    fun noSavedProgressLeavesTheSpotUnset() = runTest {
        coEvery { library.book("b") } returns book("b")
        coEvery { progress.load("b") } returns Result.success(null)
        val prepared = preparer.prepare("b")
        assertNull(prepared.savedChapter)
        assertNull(prepared.savedSid)
    }
}
