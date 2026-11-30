package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import app.auloud.player.data.ProgressRepository
import app.auloud.player.render.ChapterMediaEntry
import app.auloud.player.render.ChapterMediaMap
import app.auloud.player.render.END_OF_RENDERED_MESSAGE
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProgressRecorderTest {

    private val repo = mockk<ProgressRepository> {
        coEvery { save(any(), any(), any(), any()) } returns Result.success(Unit)
    }
    private val saver = ProgressSaver(CoroutineScope(UnconfinedTestDispatcher()), repo, { 0L }, {}, {})

    private var player: Player? = null
    private var streamOwnsSave = false
    private var loadedBook: String? = "L"
    private var map: ChapterMediaMap? = null
    private var durations = listOf(1_000L, 2_000L, 3_000L)
    private var advanceResult = false
    private var advances = 0

    private val recorder = ProgressRecorder(
        saver = saver,
        currentPlayer = { player },
        saveStream = { _, _ -> streamOwnsSave },
        loadedBookId = { loadedBook },
        currentMap = { map },
        chapterDurations = { durations },
        advanceChapter = { advances++; advanceResult },
    )

    private fun fakePlayer(index: Int, position: Long, count: Int = 3) = mockk<Player> {
        every { currentMediaItemIndex } returns index
        every { currentPosition } returns position
        every { mediaItemCount } returns count
    }

    private fun sparse() = ChapterMediaMap(
        entries = listOf(
            ChapterMediaEntry(chapterPos = 0, chapterNumber = 1, mediaIndex = 0),
            ChapterMediaEntry(chapterPos = 2, chapterNumber = 3, mediaIndex = 1),
        ),
        chapterCount = 3,
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        SkipNoticeMonitor.clear()
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        SkipNoticeMonitor.clear()
    }

    @Test
    fun nothingLoadedSavesNothing() {
        recorder.saveNow("pause")
        player = fakePlayer(1, 5_000)
        loadedBook = null
        recorder.saveNow("pause")
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun theStreamOwnsItsSave() {
        player = fakePlayer(1, 5_000)
        streamOwnsSave = true
        recorder.saveNow("pause")
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun savesKeyOnTheLoadedBookAndNegativePositionsClampToZero() {
        player = fakePlayer(1, -5)
        recorder.saveNow("pause")
        coVerify(exactly = 1) { repo.save("L", 1, 0L, null) }
    }

    @Test
    fun mediaIndexConvertsToTheManifestChapterAndUnmappedSavesNothing() {
        map = sparse()
        player = fakePlayer(1, 700)
        recorder.saveNow("seek")
        coVerify(exactly = 1) { repo.save("L", 2, 700L, null) }
        player = fakePlayer(5, 700)
        recorder.saveNow("seek")
        coVerify(exactly = 1) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun endOfBookSavesFinishedAtTheLastChapterDuration() {
        player = fakePlayer(2, 3_000)
        recorder.saveFinishedNow()
        coVerify(exactly = 1) { repo.save("L", 2, 3_000L, null) }
    }

    @Test
    fun notTheLastItemIsNotFinished() {
        player = fakePlayer(1, 2_000)
        recorder.saveFinishedNow()
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun partialBookEndAdvancesIntoTheStreamElseSurfacesTheStopMessage() {
        map = sparse()
        player = fakePlayer(1, 100, count = 2)
        advanceResult = true
        recorder.saveFinishedNow()
        assertEquals(1, advances)
        assertEquals(null, SkipNoticeMonitor.consume())
        advanceResult = false
        recorder.saveFinishedNow()
        assertEquals(END_OF_RENDERED_MESSAGE, SkipNoticeMonitor.consume())
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }
}
