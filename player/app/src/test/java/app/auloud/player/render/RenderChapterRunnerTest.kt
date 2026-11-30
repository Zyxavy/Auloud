package app.auloud.player.render

import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.EngineRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Early-exit paths of the per-chapter pipeline (no engine, no encoder): each fails the job with a named reason. */
class RenderChapterRunnerTest {

    private class Host : RenderChapterHost {
        override var bookGainsLinear: Map<String, Double> = emptyMap()
        override var chapterLabel = ""
        override var chapterSentences = 0
        override var chapterSentenceDone = 0
        override var planDone = 0
        override val planTotal = 1
        override val pauseRequested = false
        override val cancelRequested = false
        var refreshes = 0
        val failures = mutableListOf<String>()
        override fun refreshProgress() { refreshes++ }
        override fun failJob(job: RenderJob, bundleDir: String, reason: String) { failures.add(reason) }
        override fun cancelJob(job: RenderJob, bundleDir: String) {}
        override fun pauseJob(job: RenderJob, bundleDir: String) {}
        override fun persistJob(bundleDir: String, job: RenderJob) {}
    }

    private val dir = RenderBookFixtures.DIR
    private val storage = MapBookStorage()
    private val spool = MemSpoolIo()
    private val host = Host()
    private val graph = RenderGraph(EngineRegistry(emptyList()), MemRenderVoiceStore())
    private val runner = RenderChapterRunner(
        host = host,
        reader = RenderBookReader(storage),
        storage = storage,
        fileIo = spool,
        spoolIo = spool,
        progressRepository = { throw UnsupportedOperationException("not used") },
        versionOf = { null },
        freeBytes = { Long.MAX_VALUE }
    )

    private val job = RenderJob(
        bookId = "b1",
        state = RenderJobState.RUNNING,
        plan = RenderPlanner.plan("b1", 2, 0, RenderScope.WholeBook, { false }, { 1L }),
        createdAt = 1L,
        updatedAt = 1L
    )

    private fun step(pos: Int) = runBlocking {
        runner.renderOneChapterV2(
            bookId = "b1", bundleDir = dir, spoolDir = "/spool/b1", job = job, pos = pos,
            graph = graph, rerenderGainsDone = false, rerenderGainDb = null
        )
    }

    @Test
    fun unreadableManifest_failsJob() {
        assertEquals(ChapterStepV2.Stop, step(0))
        assertEquals(listOf("manifest unreadable"), host.failures)
    }

    @Test
    fun positionOutsideManifest_failsJob() {
        storage.files["$dir/manifest.json"] = RenderBookFixtures.manifest(2)
        assertEquals(ChapterStepV2.Stop, step(5))
        assertEquals(listOf("plan chapter 5 is out of range"), host.failures)
    }

    @Test
    fun readOnlyBook_failsWithPlainMessage() {
        storage.files["$dir/manifest.json"] = """{
          "spec_version": "1.1", "id": "b1", "title": "T", "type": "epub",
          "audio": {"format": "mp3", "channels": 1, "sample_rate": 24000, "bitrate_kbps": 64, "cbr": true},
          "voices": {"narrator": {"engine": "kokoro", "voice": "af_heart", "speed": 1.0, "pitch": 1.0}},
          "chapters": [{"index": 1, "title": "C", "audio": "audio/ch1.mp3", "text": "text/ch1.json", "duration_ms": 1000}]
        }"""
        assertEquals(ChapterStepV2.Stop, step(0))
        assertEquals(listOf(BookVoices.READ_ONLY_MESSAGE), host.failures)
    }

    @Test
    fun unreadableChapterText_failsJob_afterAnnouncingTheChapter() {
        storage.files["$dir/manifest.json"] = RenderBookFixtures.manifest(2)
        assertEquals(ChapterStepV2.Stop, step(1))
        assertEquals("Chapter 2", host.chapterLabel)
        assertEquals(1, host.refreshes)
        assertTrue(host.failures.single().startsWith("chapter 2: cannot read text ("))
    }

    @Test
    fun renderedChapter_withoutInstalledVoices_failsBeforeSpooling() {
        storage.files["$dir/manifest.json"] = RenderBookFixtures.manifest(2, rendered = setOf(0))
        assertEquals(ChapterStepV2.Stop, step(0))
        val reason = host.failures.single()
        assertTrue(reason, reason.startsWith("chapter 1: "))
        assertTrue(reason, reason.contains("voice screen"))
        assertEquals(0, host.refreshes)
    }

    @Test
    fun sweepChapterSpool_removesOnlyThatChaptersPcmAndIndex() {
        val dirPath = "/spool/b1"
        val own = SpoolFiles.chapterPrefix(1)
        val other = SpoolFiles.chapterPrefix(2)
        spool.writeBytes("$dirPath/${own}a.pcm", byteArrayOf(1))
        spool.writeBytes("$dirPath/${other}a.pcm", byteArrayOf(2))
        spool.writeText(SpoolFiles.indexPath(dirPath, 1), "{}")
        spool.writeText(SpoolFiles.indexPath(dirPath, 2), "{}")
        runner.sweepChapterSpool(dirPath, 1)
        assertEquals(listOf("$dirPath/${other}a.pcm"), spool.pcmPaths())
        assertTrue(spool.exists(SpoolFiles.indexPath(dirPath, 2)))
        assertTrue(!spool.exists(SpoolFiles.indexPath(dirPath, 1)))
    }
}
