package app.auloud.player.playback

import android.util.Log
import app.auloud.player.data.ProgressEntity
import app.auloud.player.data.ProgressRepository
import io.mockk.every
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
class ProgressSaverTest {

    private class FakeRepo(var fail: Boolean = false) : ProgressRepository {
        val saves = mutableListOf<List<Any?>>()
        override suspend fun save(bookId: String, chapterIndex: Int, positionMs: Long, sentenceSid: Int?): Result<Unit> {
            saves += listOf(bookId, chapterIndex, positionMs, sentenceSid)
            return if (fail) Result.failure(IllegalStateException("disk")) else Result.success(Unit)
        }
        override suspend fun load(bookId: String): Result<ProgressEntity?> = Result.success(null)
        override fun observeAll() = kotlinx.coroutines.flow.flowOf<Map<String, ProgressEntity>>(emptyMap())
        override suspend fun delete(bookId: String): Result<Unit> = Result.success(Unit)
    }

    private val repo = FakeRepo()
    private var now = 100L
    private val notices = mutableListOf<String>()
    private var started = 0
    private val saver = ProgressSaver(
        scope = CoroutineScope(UnconfinedTestDispatcher()),
        repository = repo,
        uptimeMs = { now },
        publishNotice = { notices += it },
        onSaveStarted = { started++ },
    )
    private val point = ProgressSavePolicy.SavePoint("b", 2, 500L)

    @Before
    fun mockLog() {
        mockkStatic(Log::class)
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
    }

    @After
    fun unmockLog() = unmockkStatic(Log::class)

    @Test
    fun successWritesAndAdvancesTheThrottle() {
        now = 250L
        saver.launch(point, "pause", sentenceSid = 7)
        assertEquals(listOf(listOf<Any?>("b", 2, 500L, 7)), repo.saves)
        assertEquals(250L, saver.lastSaveUptimeMs)
        assertEquals(1, started)
    }

    @Test
    fun failureLeavesTheThrottleArmed() {
        repo.fail = true
        saver.markSaved()
        now = 900L
        saver.launch(point, "periodic")
        assertEquals(100L, saver.lastSaveUptimeMs)
    }

    @Test
    fun failureStreakNotifiesAtTheThresholdThenResets() {
        repo.fail = true
        var n = 0
        while (!ProgressSavePolicy.shouldNotifySaveFailure(n + 1)) {
            saver.launch(point, "periodic")
            n++
        }
        assertEquals(emptyList<String>(), notices)
        saver.launch(point, "periodic")
        assertEquals(listOf(PlaybackService.SAVE_FAILED_MESSAGE), notices)
        repeat(n) { saver.launch(point, "periodic") }
        assertEquals(1, notices.size)
    }

    @Test
    fun successResetsTheFailureStreak() {
        repo.fail = true
        var n = 0
        while (!ProgressSavePolicy.shouldNotifySaveFailure(n + 1)) {
            saver.launch(point, "periodic")
            n++
        }
        repo.fail = false
        saver.launch(point, "periodic")
        repo.fail = true
        repeat(n) { saver.launch(point, "periodic") }
        assertEquals(emptyList<String>(), notices)
    }
}
