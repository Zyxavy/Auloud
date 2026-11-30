package app.auloud.player.playback

import android.util.Log
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.Manifest
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.TtsVoiceStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
}
