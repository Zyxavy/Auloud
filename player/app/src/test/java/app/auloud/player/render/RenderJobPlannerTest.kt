package app.auloud.player.render

import app.auloud.player.tts.TtsRole
import app.auloud.player.tts.TtsVoiceStore
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Job planning on the JVM: resume rules, fresh first-render plans and the re-render guards. */
class RenderJobPlannerTest {

    private class FakeIo(val files: MutableMap<String, String> = mutableMapOf()) : RenderFileIo {
        override fun exists(path: String) = files.containsKey(path)
        override fun readText(path: String): String =
            files[path] ?: throw IOException("$path: file not found or not readable")
        override fun writeText(path: String, text: String) { files[path] = text }
        override fun renameTempToTarget(tmpPath: String, targetPath: String): Boolean {
            val text = files.remove(tmpPath) ?: return false
            files[targetPath] = text
            return true
        }
        override fun deleteIfExists(path: String) { files.remove(path) }
    }

    private class Globals : TtsVoiceStore {
        override fun voiceId(role: TtsRole) = "system:g"
        override fun setVoiceId(role: TtsRole, voiceId: String) {}
        override fun speed(role: TtsRole) = 1.0f
        override fun setSpeed(role: TtsRole, speed: Float) {}
    }

    private val dir = RenderBookFixtures.DIR
    private val io = FakeIo()
    private val storage = MapBookStorage()
    private val published = mutableListOf<RenderJob>()
    private val done = mutableListOf<Pair<String, String>>()
    private val errors = mutableListOf<Pair<String, String>>()
    private var free = Long.MAX_VALUE

    private val planner = RenderJobPlanner(
        reader = RenderBookReader(storage),
        fileIo = io,
        versionOf = { "1" },
        notifier = object : RenderJobNotifier {
            override fun done(title: String, text: String) { done.add(title to text) }
            override fun error(title: String, text: String) { errors.add(title to text) }
        },
        globals = { Globals() },
        freeBytes = { free },
        persist = { d, job -> RenderStateStore.save(d, job, io).getOrThrow() },
        onJob = { published.add(it) },
        clock = { 5_000L }
    )

    private fun putManifest(count: Int, rendered: Set<Int> = emptySet(), extra: String = "") {
        storage.files["$dir/manifest.json"] = RenderBookFixtures.manifest(count, rendered, extra)
    }

    private fun stored(state: RenderJobState, completed: List<Int> = emptyList()): RenderJob {
        val plan = RenderPlanner.plan("b1", 2, 0, RenderScope.WholeBook, { false }, { 1L })
        return RenderJob(
            bookId = "b1", state = state, plan = plan,
            completedChapters = completed, createdAt = 1L, updatedAt = 1L
        )
    }

    private fun store(job: RenderJob) { RenderStateStore.save(dir, job, io).getOrThrow() }

    private fun plan(scope: String = RenderService.SCOPE_WHOLE_BOOK, reading: Int = 0) =
        kotlinx.coroutines.runBlocking { planner.loadOrPlanJob("b1", dir, reading, scope, 3) }

    private fun rerender(mode: String = RenderService.RERENDER_STALE_ONLY) =
        kotlinx.coroutines.runBlocking { planner.loadOrPlanRerenderJob("b1", dir, 0, mode) }

    // First render.

    @Test
    fun fresh_plansOnlyUnrenderedChapters_startingAtReadingChapter() {
        putManifest(4, rendered = setOf(0))
        val job = plan(reading = 2)!!
        assertEquals(RenderJobState.RUNNING, job.state)
        assertEquals(listOf(2, 3, 1), job.plan.orderedChapters)
        assertEquals(listOf(job), published)
        assertEquals(job, RenderStateStore.load(dir, io).getOrThrow())
    }

    @Test
    fun fresh_everythingRendered_notifiesAndPlansNothing() {
        putManifest(2, rendered = setOf(0, 1))
        assertNull(plan())
        assertEquals(listOf("Nothing needs new audio"), done.map { it.first })
        assertTrue(published.isEmpty())
    }

    @Test
    fun fresh_unreadableManifest_notifiesError() {
        assertNull(plan())
        assertEquals("Making audio failed" to "Manifest unreadable", errors.single())
    }

    // Resume.

    @Test
    fun stored_paused_resumesAsRunningWithSamePlan() {
        putManifest(2)
        val before = stored(RenderJobState.PAUSED)
        store(before)
        val job = plan()!!
        assertEquals(RenderJobState.RUNNING, job.state)
        assertEquals(before.plan, job.plan)
        assertEquals(listOf(job), published)
    }

    @Test
    fun stored_failed_retriesAsRunning() {
        putManifest(2)
        store(stored(RenderJobState.FAILED))
        assertEquals(RenderJobState.RUNNING, plan()!!.state)
    }

    @Test
    fun stored_done_notifiesComplete_andReturnsNull() {
        putManifest(2)
        store(stored(RenderJobState.DONE))
        assertNull(plan())
        assertEquals("Audio ready", done.single().first)
        assertTrue(published.isEmpty())
    }

    @Test
    fun stored_pausedWithNothingPending_isNotResumed() {
        // Characterization: the RUNNING transition refuses a plan with nothing pending, so resume bails out.
        putManifest(2)
        val all = stored(RenderJobState.PAUSED).let { it.copy(completedChapters = it.plan.orderedChapters) }
        store(all)
        assertNull(plan())
        assertTrue(published.isEmpty())
        assertEquals(RenderJobState.PAUSED, RenderStateStore.load(dir, io).getOrThrow()!!.state)
    }

    @Test
    fun stored_stillRunning_isNotResumed() {
        // RUNNING to RUNNING is not a legal move; recovery turns a killed RUNNING job into INTERRUPTED first.
        putManifest(2)
        store(stored(RenderJobState.RUNNING))
        assertNull(plan())
        assertTrue(published.isEmpty())
    }

    @Test
    fun stored_ofAnotherBook_isIgnoredAndPlansFresh() {
        putManifest(2)
        store(stored(RenderJobState.PAUSED).copy(bookId = "other"))
        val job = plan()!!
        assertEquals("b1", job.bookId)
        assertEquals(RenderJobState.RUNNING, job.state)
    }

    // Re-render.

    @Test
    fun rerender_staleChapter_isPlanned() {
        putManifest(3, rendered = setOf(1))
        val job = rerender()!!
        assertEquals(listOf(1), job.plan.orderedChapters)
        assertEquals(listOf(job), published)
    }

    @Test
    fun rerender_nothingRendered_notifiesNothingToRerender() {
        putManifest(2)
        assertNull(rerender())
        assertEquals("Nothing needs new audio", done.single().first)
    }

    @Test
    fun rerender_readOnlyBook_refusesWithPlainMessage() {
        storage.files["$dir/manifest.json"] = """{
          "spec_version": "1.1", "id": "b1", "title": "T", "type": "epub",
          "audio": {"format": "mp3", "channels": 1, "sample_rate": 24000, "bitrate_kbps": 64, "cbr": true},
          "voices": {"narrator": {"engine": "kokoro", "voice": "af_heart", "speed": 1.0, "pitch": 1.0}},
          "chapters": [{"index": 1, "title": "C", "audio": "audio/ch1.mp3", "text": "text/ch1.json", "duration_ms": 1000}]
        }"""
        assertNull(rerender())
        assertEquals("Can't make audio right now", errors.single().first)
        assertTrue(published.isEmpty())
    }

    @Test
    fun rerender_lowStorage_refusesAndCreatesNoJob() {
        putManifest(2, rendered = setOf(0))
        free = 0L
        assertNull(rerender())
        assertEquals("Can't make new audio right now", errors.single().first)
        assertTrue(published.isEmpty())
        assertNull(RenderStateStore.load(dir, io).getOrThrow())
    }

    @Test
    fun dialogueChangeIncludesUnreadableChaptersButSkipsKnownNarration() {
        putManifest(4, rendered = setOf(0, 1, 2, 3))
        val manifest = RenderBookReader(storage).readManifest(dir)!!
        val voices = app.auloud.player.tts.BookVoices.read(manifest, Globals())
        val previous = RenderStaleness.expectedFingerprint(
            voices.copy(dialogueVoiceId = "system:previous"),
            { "1" },
            setOf("narrator", "dialogue")
        )!!.toJsonObject()
        val path = "$dir/manifest.json"
        storage.files[path] = storage.files.getValue(path).replace(
            "\"duration_ms\": 60000",
            "\"duration_ms\": 60000, \"render_fingerprint\": $previous"
        )
        storage.files["$dir/text/ch1.json"] = RenderBookFixtures.chapter("narrator")
        storage.files["$dir/text/ch2.json"] = RenderBookFixtures.chapter("dialogue")
        storage.files["$dir/text/ch3.json"] = "invalid"
        assertEquals(listOf(1, 2, 3), planner.computeRerenderSelection(dir, voices))
    }

    @Test
    fun selection_returnsStaleChapters_andThrowsOnUnreadableManifest() {
        putManifest(3, rendered = setOf(0, 2))
        val manifest = RenderBookReader(storage).readManifest(dir)!!
        val voices = app.auloud.player.tts.BookVoices.read(manifest, Globals())
        assertEquals(listOf(0, 2), planner.computeRerenderSelection(dir, voices, 0))
        storage.files.clear()
        try {
            planner.computeRerenderSelection(dir, voices, 0)
            org.junit.Assert.fail("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertNotNull(e.message)
        }
    }
}
