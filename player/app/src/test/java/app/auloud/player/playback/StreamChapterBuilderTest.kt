package app.auloud.player.playback

import android.util.Log
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.Manifest
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FakeSharedPreferences
import app.auloud.player.tts.FakeStreamTtsDriver
import app.auloud.player.tts.LiveDialogueVoices
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.tts.TtsRole
import app.auloud.player.tts.TtsVoiceStore
import app.auloud.player.tts.VoiceTier
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Refusal paths of the stream build: each publishes one notice and yields null. */
class StreamChapterBuilderTest {

    private val builder = StreamChapterBuilder(
        storage = mockk<BundleStorage>(),
        voiceStore = { mockk<TtsVoiceStore>() },
        driverFactory = { error("driver must not be built before the text loads") },
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        SkipNoticeMonitor.clear()
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        SkipNoticeMonitor.clear()
    }

    private fun manifestWith(vararg textPaths: String): Manifest {
        val chapters = textPaths.mapIndexed { i, path ->
            mockk<ChapterInfo> {
                every { index } returns i
                every { text } returns path
            }
        }
        return mockk { every { this@mockk.chapters } returns chapters }
    }

    @Test
    fun unknownChapterIsRefused() = runTest {
        assertNull(builder.build("/b", manifestWith("c0.json"), 5, null))
        assertEquals("stream unavailable (unknown chapter)", SkipNoticeMonitor.consume())
    }

    @Test
    fun unsafeTextPathIsRefusedBeforeAnyStorageAccess() = runTest {
        assertNull(builder.build("/b", manifestWith("../c0.json"), 0, null))
        assertEquals("stream unavailable (chapter text path unsafe)", SkipNoticeMonitor.consume())
    }

    private fun chapter(): Pair<Manifest, BundleStorage> {
        val manifest = manifestWith("c0.json").also {
            every { it.specVersion } returns "2.0"
            every { it.voices } returns emptyMap()
            every { it.title } returns "Book"
            every { it.id } returns "stream-test"
        }
        val storage = mockk<BundleStorage> {
            every { exists("/b/c0.json") } returns true
            every { sizeBytes("/b/c0.json") } returns null
            every { readText("/b/c0.json") } returns """
                {"spec_version":"2.0","chapter":1,"title":"Chapter","blocks":[{"id":1,"type":"para","sentences":[
                  {"sid":1,"speaker":"dialogue","text":"“Wait,”"},
                  {"sid":2,"speaker":"narrator","text":" she said."},
                  {"sid":3,"speaker":"dialogue","text":"“Okay.”"}
                ]}]}
            """.trimIndent()
        }
        return manifest to storage
    }

    @Test
    fun neuralChapterKeepsBothSpeakerIdsAndDoesNotBindSystemSpeech() = runTest {
        val (manifest, storage) = chapter()
        val store = PrefsTtsStore(FakeSharedPreferences())
        store.setVoiceId(TtsRole.Narrator, "kitten:0")
        store.setVoiceId(TtsRole.Dialogue, "kitten:1")
        store.setLiveDialogueVoices(LiveDialogueVoices(true, "system:other", "system:other"))
        val driver = FakeStreamTtsDriver().apply { voices = setOf("kitten:0", "kitten:1") }
        val builder = StreamChapterBuilder(
            storage, { store }, { error("Unexpected Android binding") },
            neuralFactory = { bookId, narrator, dialogue ->
                assertEquals(manifest.id, bookId)
                if (narrator == "kitten:0" && dialogue == "kitten:1") driver else null
            }
        )
        val built = checkNotNull(builder.build("/b", manifest, 0, 2))
        assertEquals(driver, built.driver)
        assertEquals(2, built.input.startSid)
        assertEquals(mapOf(TtsRole.Narrator to "kitten:0", TtsRole.Dialogue to "kitten:1"), built.input.voiceNames)
        assertEquals(emptyMap<Int, String>(), built.input.voiceOverrides)
        assertEquals(false, driver.shutDown)
        store.setLiveDialogueVoices(LiveDialogueVoices())
        assertEquals(built.selection, StreamSelection.read(manifest, store))
        store.setVoiceId(TtsRole.Dialogue, "system:other")
        assertNull(builder.build("/b", manifest, 0, null))
        assertEquals(true, SkipNoticeMonitor.consume()?.contains("Choose voices"))
    }

    @Test
    fun slowRenderChoiceDoesNotStartLiveSynthesis() = runTest {
        val (manifest, storage) = chapter()
        val store = PrefsTtsStore(FakeSharedPreferences())
        store.saveVoicePair(null, "kitten:0", "kitten:1")
        store.saveMeasuredSpeeds(mapOf(VoiceTier.High to 1.1f))
        val builder = StreamChapterBuilder(
            storage, { store }, { error("Unexpected Android binding") },
            neuralFactory = { _, _, _ -> error("Slow pack should remain render-only") }
        )
        assertNull(builder.build("/b", manifest, 0, null))
        SkipNoticeMonitor.consume()
    }

    @Test
    fun removedGlobalPackFallsBackWithoutChangingTheSavedRoles() = runTest {
        val (manifest, storage) = chapter()
        val store = PrefsTtsStore(FakeSharedPreferences())
        store.saveVoicePair(VoiceTier.High, "kitten:0", "kitten:1")
        val driver = FakeStreamTtsDriver().apply {
            voices = setOf("offline")
            defaultVoice = "offline"
        }
        val builder = StreamChapterBuilder(storage, { store }, { driver })
        val built = checkNotNull(builder.build("/b", manifest, 0, null))
        assertEquals(setOf("offline"), built.input.voiceNames.values.toSet())
        assertEquals("kitten:1", store.voiceId(TtsRole.Dialogue))
        assertEquals(true, SkipNoticeMonitor.consume()?.contains("offline Android"))
        driver.voices = emptySet()
        assertNull(builder.build("/b", manifest, 0, null))
        assertEquals(true, driver.shutDown)
    }

    @Test
    fun cancelledStartReleasesAnInitializingDriver() = runTest {
        val (manifest, storage) = chapter()
        val driver = FakeStreamTtsDriver().apply { isReady = false }
        val store = PrefsTtsStore(FakeSharedPreferences())
        val created = CompletableDeferred<Unit>()
        val builder = StreamChapterBuilder(storage, { store }, { created.complete(Unit); driver })
        val job = launch {
            builder.build("/b", manifest, 0, null)
        }
        created.await()
        job.cancelAndJoin()
        assertEquals(true, driver.shutDown)
    }

    @Test
    fun aNewLiveChapterLoadsTheSavedModeAndRetainsItsDialogueFallback() = runTest {
        val (manifest, storage) = chapter()
        val store = PrefsTtsStore(FakeSharedPreferences())
        val driver = FakeStreamTtsDriver().apply {
            defaultVoice = "plain"
            voices = setOf("plain", "two")
        }
        val builder = StreamChapterBuilder(storage, { store }, { driver })
        val defaultMode = checkNotNull(builder.build("/b", manifest, 0, 3)).input
        assertEquals(emptyMap<Int, String>(), defaultMode.voiceOverrides)
        store.setLiveDialogueVoices(LiveDialogueVoices(true, "system:missing", "system:two"))
        val experimental = checkNotNull(builder.build("/b", manifest, 0, 3)).input
        assertEquals(mapOf(1 to "two"), experimental.voiceOverrides)
        assertEquals("plain", experimental.voiceNames[TtsRole.Dialogue])
        assertEquals(defaultMode.sentences, experimental.sentences)
        assertEquals(3, experimental.startSid)
    }
}
