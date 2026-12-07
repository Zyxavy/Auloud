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
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.tts.PrefsTtsStore
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private fun manifest(narrator: String = "narr") = BundleParser.parseText(
        """
        {"spec_version": "2.0", "id": "b1", "title": "T", "type": "epub",
         "render_state": "partial", "audio": {"format": "m4a"},
         "voices": {"narrator": {"engine": "system", "voice": "$narrator", "speed": 1.0, "pitch": 1.0}},
         "chapters": [{"index": 1, "title": "Ch 1", "audio": "audio/ch001.m4a",
           "text": "text/ch001.json", "duration_ms": 60000,
           "render_fingerprint": ${Json.encodeToString(JsonObject.serializer(), fp.toJsonObject())}}]}
        """.trimIndent()
    ).getOrThrow()

    @Test
    fun staleCount_readsChapterTextUnderTrimmedBundleDir_andSurvivesUnreadableText() {
        val asked = mutableListOf<String>()
        val storage = object : BundleStorage by FileBundleStorage() {
            override fun readText(path: String): String {
                asked += path
                throw java.io.IOException("locked")
            }
        }
        val count = LibraryStaleReader(storage, PrefsTtsStore(FakeSharedPreferences())) { "v1" }
            .count(manifest(), "/books/b1/")
        assertEquals(listOf("/books/b1/text/ch001.json"), asked)
        assertNotNull(count)
    }

    @Test
    fun staleCount_throwingGlobals_isNull() {
        val count = LibraryStaleReader(FileBundleStorage(), PrefsTtsStore(FakeSharedPreferences())) {
            error("boom")
        }.count(manifest(), "/books/b1")
        assertNull(count)
    }

    @Test
    fun unchangedTextReusesRolesButVoiceAndTextEditsReclassify() {
        val chapter = File(tmp.newFolder("text"), "ch001.json")
        fun writeRole(role: String) {
            chapter.writeText(
                """{"spec_version":"2.0","chapter":1,"title":"Ch 1","duration_ms":60000,
                  "blocks":[{"id":1,"type":"para","sentences":[{"sid":1,"speaker":"$role",
                  "start_ms":0,"end_ms":60000,"text":"Hello."}]}]}"""
            )
        }
        writeRole("narrator")
        val modified = chapter.lastModified()
        val files = FileBundleStorage()
        var reads = 0
        val storage = object : BundleStorage by files {
            override fun readText(path: String): String {
                reads++
                return files.readText(path)
            }
        }
        val reader = LibraryStaleReader(storage, PrefsTtsStore(FakeSharedPreferences())) { "v1" }
        val root = tmp.root.absolutePath
        assertEquals(0, reader.count(manifest(), root))
        assertEquals(1, reader.count(manifest("changed"), root))
        assertEquals(1, reads)

        writeRole("dialogue")
        assertTrue(chapter.setLastModified(modified + 2_000L))
        assertEquals(1, reader.count(manifest(), root))
        assertEquals(2, reads)
    }
}
