package app.auloud.player.library

import app.auloud.player.bundle.BundleParser
import app.auloud.player.render.JavaFileRenderIo
import app.auloud.player.render.RenderFingerprint
import app.auloud.player.render.RenderJob
import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderJobState
import app.auloud.player.render.RenderPlan
import app.auloud.player.render.RenderScope
import app.auloud.player.render.RenderStateStore
import app.auloud.player.storage.FakeSharedPreferences
import app.auloud.player.tts.PrefsTtsStore
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** SPLIT: the library chip readers moved out of MainActivity; failures read as no chip. */
class LibraryReadersTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun job(chapters: List<Int>, done: List<Int>) = RenderJob(
        bookId = "b1",
        state = RenderJobState.RUNNING,
        plan = RenderPlan(
            bookId = "b1", chapterCount = 4, startChapter = 1,
            scope = RenderScope.NextN(2), orderedChapters = chapters, createdAt = 1L
        ),
        completedChapters = done, currentChapter = null, createdAt = 1L, updatedAt = 1L
    )

    private fun save(dir: String, job: RenderJob) =
        RenderStateStore.save(dir, job, JavaFileRenderIo(), { }).getOrThrow()

    @Test
    fun renderJob_missingFile_isNull() {
        assertNull(readRenderJobProgress(tmp.root.absolutePath))
    }

    @Test
    fun renderJob_savedJob_reportsDoneOverTotal() {
        val dir = tmp.root.absolutePath
        save(dir, job(listOf(1, 2), listOf(1)))
        assertEquals(
            RenderJobProgress(done = 1, total = 2, state = RenderJobState.RUNNING),
            readRenderJobProgress(dir)
        )
    }

    @Test
    fun renderJob_emptyPlan_isNull() {
        val dir = tmp.root.absolutePath
        save(dir, job(emptyList(), emptyList()))
        assertNull(readRenderJobProgress(dir))
    }

    @Test
    fun renderJob_corruptFile_isNull() {
        File(tmp.root, RenderStateStore.STATE_FILE).writeText("{not json")
        assertNull(readRenderJobProgress(tmp.root.absolutePath))
    }

    private val fp = RenderFingerprint(
        engine = "system",
        voices = mapOf("narrator" to "system:narr"),
        speeds = mapOf("narrator" to 1.0f),
        engineVersions = mapOf("system" to "v1")
    )

    private fun manifest() = BundleParser.parseText(
        """
        {"spec_version": "2.0", "id": "b1", "title": "T", "type": "epub",
         "render_state": "partial", "audio": {"format": "m4a"},
         "voices": {"narrator": {"engine": "system", "voice": "narr", "speed": 1.0, "pitch": 1.0}},
         "chapters": [{"index": 1, "title": "Ch 1", "audio": "audio/ch001.m4a",
           "text": "text/ch001.json", "duration_ms": 60000,
           "render_fingerprint": ${Json.encodeToString(JsonObject.serializer(), fp.toJsonObject())}}]}
        """.trimIndent()
    ).getOrThrow()

    @Test
    fun staleCount_readsChapterTextUnderTrimmedBundleDir_andSurvivesUnreadableText() {
        val asked = mutableListOf<String>()
        val count = readStaleCount(
            manifest = manifest(),
            bundleDir = "/books/b1/",
            readText = { path -> asked += path; throw java.io.IOException("locked") },
            globals = PrefsTtsStore(FakeSharedPreferences()),
            versionOf = { "v1" }
        )
        assertEquals(listOf("/books/b1/text/ch001.json"), asked)
        assertNotNull(count)
    }

    @Test
    fun staleCount_throwingGlobals_isNull() {
        val count = readStaleCount(
            manifest = manifest(),
            bundleDir = "/books/b1",
            readText = { "" },
            globals = PrefsTtsStore(FakeSharedPreferences()),
            versionOf = { error("boom") }
        )
        assertNull(count)
    }
}
