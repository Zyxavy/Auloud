package app.auloud.player.storage

import app.auloud.player.bundle.Block
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Sentence
import app.auloud.player.tts.StreamTextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordedWordsTest {
    @get:Rule val folder = TemporaryFolder()
    private val chapter = ChapterText("1.1", 1, "Test", 700, listOf(
        Block(1, "para", sentences = listOf(
            Sentence(1, "narrator", 0, 400, "📚 Go go"),
            Sentence(2, "narrator", 450, 700, "Stop.")
        ))
    ))

    private fun report(text: String = "t", audio: String = "a") = """
        {"schema":1,"chapter":1,"offset_unit":"utf16","chapter_sha256":"$text","audio_sha256":"$audio",
         "sentences":[{"sid":1,"status":"aligned","words":[
           {"start":3,"end":5,"onset_ms":50},{"start":6,"end":8,"onset_ms":200}]},
           {"sid":2,"status":"fallback","words":[]}]}
    """.trimIndent()

    @Test fun seeksAndGapsUseTheMediaClock() {
        val index = RecordedWords.parse(report(), chapter, "t", "a")
        assertNull(index.at(1, 49))
        assertEquals(StreamTextRange(1, 6, 8), index.at(1, 200))
        assertEquals(StreamTextRange(1, 3, 5), index.at(1, 199))
        assertNull(index.at(1, 400))
        assertNull(index.at(2, 500))
    }

    @Test fun invalidRangesAndVersionsAreRejected() {
        for (bad in listOf("3" to "1", "200" to "49", "200" to "400", "utf16" to "bytes",
            "\"schema\":1" to "\"schema\":2")) {
            val raw = report().replace(bad.first, bad.second)
            assertTrue(runCatching { RecordedWords.parse(raw, chapter, "t", "a") }.isFailure)
        }
    }

    @Test fun changedAudioOrTextCannotReuseTimings() {
        val text = folder.newFile("text")
        val audio = folder.newFile("audio")
        text.writeText("abc")
        val cache = RecordedWordCache(folder.root, "book", FileBundleStorage(), folder.root.path,
            ChapterInfo(1, "Test", "text", "audio"), chapter)
        val raw = report("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        assertNull(cache.load())
        cache.install(raw.byteInputStream())
        assertTrue(runCatching { cache.install(report().byteInputStream()) }.isFailure)
        assertEquals(StreamTextRange(1, 3, 5), cache.load()?.at(1, 50))
        audio.writeText("new audio")
        assertTrue(runCatching { cache.load() }.isFailure)
        audio.writeText("")
        text.writeText("edited")
        assertTrue(runCatching { cache.load() }.isFailure)
    }
}
