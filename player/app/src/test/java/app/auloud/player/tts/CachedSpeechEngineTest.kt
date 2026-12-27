package app.auloud.player.tts

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CachedSpeechEngineTest {
    @get:Rule val folder = TemporaryFolder()
    private val voice = TtsVoice("piper:one", "piper")
    private val rows = mutableMapOf<Pair<String, String>, SynthesizedAudio>()
    private val storage = object : SpeechCache {
        override fun get(bookId: String, key: String) = rows[bookId to key]
        override fun put(bookId: String, key: String, audio: SynthesizedAudio) {
            rows[bookId to key] = audio
        }
        override fun removeBook(bookId: String) {
            rows.keys.removeAll { it.first == bookId }
        }
    }
    private var calls = 0
    private val engine = object : TtsEngine {
        override val namespace = "piper"
        override fun voices() = listOf(voice)
        override fun capabilities() = TtsCapabilities(false, 1, 22050)
        override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float) =
            SynthesizedAudio(22050, floatArrayOf(++calls / 10f, -0.123456f, 0f))
    }

    @Test
    fun freshEngineReusesExactAudioOnlyForMatchingInputs() = runTest {
        fun open(book: String = "one", model: String = "model") =
            CachedSpeechEngine(engine, storage, book, model)
        val first = open().synthesize("Hello!", voice, 1f)
        assertEquals(first, open().synthesize("Hello!", voice, 1f))
        assertEquals(1, calls)
        open().synthesize("hello!", voice, 1f)
        open().synthesize("Hello!", voice.copy(id = "piper:two"), 1f)
        open().synthesize("Hello!", voice, 1.1f)
        open(model = "next").synthesize("Hello!", voice, 1f)
        open(book = "other").synthesize("Hello!", voice, 1f)
        assertEquals(6, calls)
        assertFalse(rows.keys.any { "Hello" in it.second })
    }

    @Test
    fun deletionRevokesInFlightPublishButAllowsReimportAndKeepsOtherBooks() = runTest {
        val sessions = SpeechSessions(storage)
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val slow = object : TtsEngine by engine {
            override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float): SynthesizedAudio {
                started.complete(Unit)
                resume.await()
                return engine.synthesize(text, voice, speed)
            }
        }
        val old = CachedSpeechEngine(slow, sessions.open("one"), "one", "v1")
        val other = CachedSpeechEngine(engine, sessions.open("two"), "two", "v1")
        val keep = other.synthesize("line", voice, 1f)
        val work = async { old.synthesize("line", voice, 1f) }
        started.await()
        sessions.remove("one")
        resume.complete(Unit)
        work.await()
        assertEquals(1, rows.size)
        val fresh = CachedSpeechEngine(engine, sessions.open("one"), "one", "v1")
        fresh.synthesize("line", voice, 1f)
        assertEquals(keep, other.synthesize("line", voice, 1f))
        assertEquals(3, calls)
    }

    @Test
    fun modifiedPronunciationDataInvalidatesAnOtherwiseIdenticalPack() = runTest {
        val sessions = SpeechSessions(storage)
        val data = folder.newFolder(PIPER_ESPEAK_DIRNAME)
        val rules = File(data, "rules").apply { writeText("a") }
        val pack = VerifiedPiperPack(folder.root, File(folder.root, "voice"), PiperPackSpec())
        suspend fun load() = BookSpeech("book", sessions).piper(engine, pack).synthesize("word", voice, 1f)
        assertEquals(load(), load())
        assertEquals(1, calls)
        rules.writeText("b")
        load()
        assertEquals(2, calls)
    }
}
