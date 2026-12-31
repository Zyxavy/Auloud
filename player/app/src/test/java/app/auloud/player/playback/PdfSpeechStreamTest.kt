package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.ProgressRepository
import app.auloud.player.reader.PdfGlyph
import app.auloud.player.reader.PdfSelection
import app.auloud.player.tts.StreamTtsDriver
import app.auloud.player.tts.TtsRole
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * WP24 (PDF5): isolated on-demand preview speech in [StreamSession] through
 * [PdfSpeechBridge], [PdfSpeechRequest] and [PdfSpeechPage] without any fake
 * bundle or DB progress entry.
 */
@UnstableApi
@OptIn(ExperimentalCoroutinesApi::class)
class PdfSpeechStreamTest {

    private val events = CopyOnWriteArrayList<String>()
    private val buildRequests = CopyOnWriteArrayList<String>()
    private val callbacks = CopyOnWriteArrayList<StreamPlayerCallbacks>()
    private val voices = CopyOnWriteArrayList<StreamVoice>()
    private val players = CopyOnWriteArrayList<Player>()
    private val selection = mockk<StreamSelection>()
    private var activeBridgeRequest: PdfSpeechRequest? = null
    private var pdfRefusalMessage: String? = null
    private var voiceSpeaking = true
    private enum class Failure { Factory, Load, Attach, Play }
    private var failure: Failure? = null

    private inner class FakeHost : StreamHost {
        override var currentBookId: String? = null
        override var loadedBookId: String? = null
        override val manifest: Manifest? = null
        override var bundlePath: String? = null
        override var loadGeneration = 0
        val rendered = mockk<Player>(relaxed = true)
        var attached: Player? = rendered
        override val sessionPlayer: Player? get() = attached
        override fun nextLoadGeneration() = ++loadGeneration
        override fun renderedChapterPosOrZero() = 0
        override fun playRenderedChapter(chapterPos: Int, startMs: Long) = false
        override fun clearPendingStreamChapter() { events += "clearPending" }
        override fun setSessionPlayer(player: Player) {
            attached = player
            check(failure != Failure.Attach)
            events += "attach:${System.identityHashCode(player)}"
        }
        override fun pauseRendered() { events += "pauseRendered" }
        override fun attachRenderedPaused() {
            attached = rendered
            events += "attachRenderedPaused"
        }
        override fun loadBook(bookId: String) { events += "loadBook:$bookId" }
        override fun abandonLoadedBook() { events += "abandon" }
        override fun stopService() { events += "stopService" }
    }

    private val host = FakeHost()
    private val gap = fakeGapLock(events)
    private val repo = mockk<ProgressRepository> {
        coEvery { save(any(), any(), any(), any()) } returns Result.success(Unit)
    }
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = CoroutineScope(dispatcher)
    private val saver = ProgressSaver(
        CoroutineScope(UnconfinedTestDispatcher()), repo, { 0L }, {}, {}
    )

    private fun newDriver(): StreamTtsDriver = mockk(relaxed = true) {
        every { shutdown() } answers { events += "shutdown" }
    }

    private fun pdfPage(text: String): PdfSpeechPage {
        val glyphs = buildList {
            var x = 0.08f
            for (ch in text) {
                add(PdfGlyph(ch.toString(), x, 0.10f, x + 0.012f, 0.12f))
                x += 0.012f
            }
        }
        return checkNotNull(PdfSpeechPage.from(PdfSelection(glyphs)))
    }

    private fun takeRequest(
        id: String,
        page: Int,
        sid: Int,
        pageCount: Int,
        initial: PdfSpeechPage,
        extract: suspend (Int) -> PdfSpeechPage?,
    ): PdfSpeechRequest {
        val request = PdfSpeechRequest(id, page, sid, pageCount, initial, extract)
        val token = PdfSpeechBridge.offer(request)
        val taken = checkNotNull(PdfSpeechBridge.take(token))
        activeBridgeRequest = taken
        return taken
    }

    private fun session(maxBlankPdfPages: Int = StreamSession.DEFAULT_MAX_BLANK_PDF_PAGES) = StreamSession(
        scope = scope,
        host = host,
        saver = saver,
        streamGap = gap,
        io = dispatcher,
        buildChapter = { _, _, _, _ -> error("bundle build must not run for PDF preview") },
        voiceFactory = { driver, _, cb ->
            check(failure != Failure.Factory)
            callbacks += cb
            val player = mockk<Player>(relaxed = true)
            players += player
            val index = voices.size
            val voice = mockk<StreamVoice>(relaxed = true) {
                every { asPlayer() } returns player
                every { load(any()) } answers { check(failure != Failure.Load); true }
                every { play() } answers { check(failure != Failure.Play) }
                every { isSpeaking } answers { voiceSpeaking }
                every { currentSid } returns MutableStateFlow(1)
                var retired = false
                every { retire() } answers {
                    retired = true
                    driver.shutdown()
                }
                every { release() } answers {
                    check(host.attached !== player) { "released the attached player" }
                    if (!retired) driver.shutdown()
                    events += "release:$index"
                }
            }
            voices += voice
            voice
        },
        isRenderRunning = { false },
        sendRenderPause = {},
        sendRenderResume = {},
        buildPdfPage = { page, pageNumber, pageCount, startSid ->
            buildRequests += "$pageNumber/${pageCount}@${startSid ?: 0}"
            val refusal = pdfRefusalMessage
            if (refusal != null) {
                StreamBuildResult.Refused(refusal)
            } else {
                val resolvedSid = page.sentences.firstOrNull { it.sid == startSid }?.sid
                    ?: page.sentences.first().sid
                StreamBuildResult.Ready(
                    BuiltStream(
                        newDriver(),
                        StreamChapterInput(
                            sentences = page.sentences,
                            startSid = resolvedSid,
                            voiceNames = mapOf(TtsRole.Narrator to "voice", TtsRole.Dialogue to "voice"),
                            speeds = mapOf(TtsRole.Narrator to 1.0f, TtsRole.Dialogue to 1.0f),
                            volumes = mapOf(TtsRole.Narrator to 1.0f, TtsRole.Dialogue to 1.0f),
                            pausesAfterSid = emptyMap(),
                            title = "Page $pageNumber of $pageCount",
                            bookTitle = "PDF preview",
                        ),
                        selection,
                    )
                )
            }
        },
        maxBlankPdfPages = maxBlankPdfPages,
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        StreamSidMonitor.opened("some-prior-book")
        StreamSidMonitor.clear()
        SkipNoticeMonitor.clear()
    }

    @After
    fun tearDown() {
        runBlocking { withTimeout(5_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
        activeBridgeRequest?.let { PdfSpeechBridge.clear(it) }
        activeBridgeRequest = null
        unmockkStatic(Log::class)
        StreamSidMonitor.clear()
        SkipNoticeMonitor.clear()
    }

    private fun awaitEvent(event: String, count: Int = 1) {
        val end = System.currentTimeMillis() + 5_000
        while (events.count { it == event } < count) {
            check(System.currentTimeMillis() < end) { "timeout waiting for $event; saw $events" }
            Thread.sleep(5)
        }
    }

    private fun awaitAttached(count: Int) {
        val end = System.currentTimeMillis() + 5_000
        while (events.count { it.startsWith("attach:") } < count) {
            check(System.currentTimeMillis() < end) { "timeout waiting for attach; saw $events" }
            Thread.sleep(5)
        }
        org.junit.Assert.assertSame(players[count - 1], host.attached)
    }

    private fun awaitUntil(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timeout; saw $events" }
            Thread.sleep(5)
        }
    }

    @Test
    fun startsAtSelectedPageAndSidWithoutScanningEarlierPagesOrSavingToDb() {
        val page20 = pdfPage("First sentence. Second sentence.")
        val touched = CopyOnWriteArrayList<Int>()
        val request = takeRequest("preview:doc1", page = 20, sid = 2, pageCount = 30, initial = page20) { p ->
            touched += p
            if (p < 20) error("must not scan earlier page $p")
            null
        }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        assertEquals(listOf("20/30@2"), buildRequests.toList())
        assertTrue(touched.none { it < 20 })
        // Highlight only advances from actual playback callbacks, not prefetch.
        assertNull(PdfSpeechBridge.state.value?.speaking)

        callbacks[0].onSidChanged(2)
        awaitUntil { PdfSpeechBridge.state.value?.speaking?.sid == 2 }
        assertEquals(20, PdfSpeechBridge.state.value?.speaking?.page)
        assertEquals(page20.text, PdfSpeechBridge.state.value?.speaking?.text)

        callbacks[0].onPausedSeek(1)
        assertEquals(2, PdfSpeechBridge.state.value?.speaking?.sid)

        // Saves are owned and suppressed (no DB entry for preview sessions).
        assertNull(s.attachedSaveOrNull(players[0]))
        assertTrue(s.saveAttached(players[0], "periodic"))
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun advancesAcrossBlankPagesAndStopsCleanlyAtEnd() {
        val page2 = pdfPage("Page two line.")
        val page4 = pdfPage("Page four line.")
        val request = takeRequest("preview:doc2", page = 2, sid = 1, pageCount = 5, initial = page2) { p ->
            when (p) {
                3 -> null
                4 -> page4
                5 -> null
                else -> error("unexpected page $p")
            }
        }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)
        callbacks[0].onSidChanged(1)
        awaitUntil { PdfSpeechBridge.state.value?.speaking?.page == 2 }

        // Complete page 2: skips blank page 3 and attaches page 4 while keeping deferred player.
        every { voices[0].isAdvancing } returns true
        callbacks[0].onChapterDone()
        awaitAttached(2)
        awaitEvent("release:0")
        assertEquals(listOf("2/5@1", "4/5@0"), buildRequests.toList())
        callbacks[1].onSidChanged(1)
        awaitUntil { PdfSpeechBridge.state.value?.speaking?.page == 4 }
        assertEquals(4, s.streamChapterPos)

        // Complete page 4: trailing blank page 5 ends cleanly with no error and no DB write.
        every { voices[1].isAdvancing } returns true
        callbacks[1].onChapterDone()
        awaitEvent("stopService")
        assertNull(PdfSpeechBridge.state.value)
        assertFalse(s.isPdfActive)
        assertNull(s.streamPlayer)
        assertTrue("attachRenderedPaused" in events)
        verify(exactly = 1) { voices[1].finishAdvance() }
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun pageLoadFailureIsDistinguishableFromBlankAndReportsError() {
        val page1 = pdfPage("Page one line.")
        val request = takeRequest("preview:err", page = 1, sid = 1, pageCount = 3, initial = page1) { p ->
            if (p == 2) throw IOException("Uncertain PDF reading order. Try Text view.")
            null
        }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        every { voices[0].isAdvancing } returns true
        callbacks[0].onChapterDone()
        awaitEvent("stopService")

        assertEquals("Uncertain PDF reading order. Try Text view.", PdfSpeechBridge.state.value?.error)
        assertFalse(s.isPdfActive)
        assertFalse(events.any { it.startsWith("loadBook:") })
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun engineFailureReportsToBridgeWithoutReloadingLibraryBook() {
        val page1 = pdfPage("Hello world.")
        val request = takeRequest("preview:fail", page = 1, sid = 1, pageCount = 1, initial = page1) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        callbacks[0].onStreamFailed()
        awaitEvent("stopService")

        assertEquals(PlaybackService.STREAM_FAILED_MESSAGE, PdfSpeechBridge.state.value?.error)
        assertFalse(events.any { it.startsWith("loadBook:") })
        assertNull(s.streamPlayer)
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun stopCallbackClearsBridgeAndDetachesCleanly() {
        val page1 = pdfPage("Stop test sentence.")
        val request = takeRequest("preview:stop", page = 1, sid = 1, pageCount = 2, initial = page1) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)
        callbacks[0].onSidChanged(1)
        awaitUntil { PdfSpeechBridge.state.value?.speaking?.sid == 1 }

        callbacks[0].onStopped()
        awaitEvent("stopService")
        awaitEvent("release:0")

        assertNull(PdfSpeechBridge.state.value)
        assertFalse(s.isPdfActive)
        assertNull(StreamSidMonitor.bookId)
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun switchingToLibraryBookStopsPdfSpeechAndClearsBridge() {
        val page1 = pdfPage("Switch away sentence.")
        val request = takeRequest("preview:switch", page = 1, sid = 1, pageCount = 2, initial = page1) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        s.stopStreamIfOtherBook("library-book-uuid")
        awaitEvent("release:0")

        assertNull(PdfSpeechBridge.state.value)
        assertFalse(s.isPdfActive)
        assertNull(s.streamBookId)
        assertTrue("attachRenderedPaused" in events)
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun voiceChangeInvalidatesPdfSpeechAndIgnoresLateCallbacks() {
        val page1 = pdfPage("Voice change sentence.")
        val request = takeRequest("preview:voice", page = 1, sid = 1, pageCount = 2, initial = page1) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        // Identical selection does not disturb playback.
        s.invalidateVoices(selection)
        assertTrue(s.isPdfActive)

        // Different selection stops playback, clears bridge, and ignores late callbacks.
        s.invalidateVoices(mockk())
        awaitEvent("release:0")
        awaitEvent("abandon")
        assertNull(PdfSpeechBridge.state.value)
        assertFalse(s.isPdfActive)

        callbacks[0].onSidChanged(1)
        callbacks[0].onChapterDone()
        assertNull(PdfSpeechBridge.state.value)
        assertEquals(1, buildRequests.size)
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun newPdfRequestCancelsInFlightAdvanceAndReplacesSession() {
        val page1 = pdfPage("Page one.")
        val page2Gate = CompletableDeferred<PdfSpeechPage?>()
        val first = takeRequest("preview:r1", page = 1, sid = 1, pageCount = 2, initial = page1) { p ->
            if (p == 2) page2Gate.await() else null
        }
        val s = session()
        s.startPdfSpeech(first, host.loadGeneration)
        awaitAttached(1)

        // Advance starts loading page 2 and suspends on page2Gate.
        assertTrue(s.advanceChapter(1))

        // New request supersedes while page 2 is still in flight.
        val page9 = pdfPage("Page nine.")
        val second = takeRequest("preview:r2", page = 9, sid = 1, pageCount = 10, initial = page9) { null }
        s.startPdfSpeech(second, host.nextLoadGeneration())
        awaitAttached(2)

        callbacks[1].onSidChanged(1)
        awaitUntil { PdfSpeechBridge.state.value?.id == "preview:r2" && PdfSpeechBridge.state.value?.speaking?.page == 9 }
        assertEquals("preview:r2", s.streamBookId)
        assertEquals(9, s.streamChapterPos)
        page2Gate.cancel()
    }

    @Test
    fun blankPageScanIsBoundedAndStopsCleanly() {
        val page1 = pdfPage("Page one.")
        val scanned = CopyOnWriteArrayList<Int>()
        val request = takeRequest("preview:bound", page = 1, sid = 1, pageCount = 100, initial = page1) { p ->
            scanned += p
            null
        }
        val s = session(maxBlankPdfPages = 3)
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        every { voices[0].isAdvancing } returns true
        callbacks[0].onChapterDone()
        awaitEvent("stopService")

        // Scans at most maxBlankPdfPages + 1 blank pages before stopping cleanly (never all 99).
        assertNull(PdfSpeechBridge.state.value)
        assertTrue(scanned.maxOrNull()!! <= 6)
        assertFalse(s.isPdfActive)
    }

    @Test
    fun voiceBuildRefusalReportsErrorToBridge() {
        pdfRefusalMessage = "stream unavailable (no offline system voice)"
        val page1 = pdfPage("Refused voice test.")
        val request = takeRequest("preview:refused", page = 1, sid = 1, pageCount = 1, initial = page1) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitEvent("stopService")

        assertEquals("stream unavailable (no offline system voice)", PdfSpeechBridge.state.value?.error)
        assertEquals(0, voices.size)
        assertFalse(s.isPdfActive)
    }

    @Test
    fun previousAndNextNavigationRespectBoundaries() {
        val page1 = pdfPage("Page one.")
        val page2 = pdfPage("Page two.")
        val request = takeRequest("preview:nav", page = 2, sid = 1, pageCount = 2, initial = page2) { p ->
            when (p) {
                1 -> page1
                2 -> page2
                else -> null
            }
        }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        // Already at last page: next returns false.
        assertFalse(s.advanceChapter(1))
        // Step back to page 1.
        assertTrue(s.advanceChapter(-1))
        awaitAttached(2)
        awaitUntil { s.streamChapterPos == 1 }
        // At first page: previous returns false.
        assertFalse(s.advanceChapter(-1))
    }

    @Test
    fun destroyEndsPdfCleanlyWithoutWritingProgress() {
        val page1 = pdfPage("Destroy test.")
        val request = takeRequest("preview:destroy", page = 1, sid = 1, pageCount = 2, initial = page1) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)

        assertNull(s.attachedSaveOrNull(players[0]))
        s.endGapAndReleaseDeferred()
        assertNull(PdfSpeechBridge.state.value)
        assertFalse(s.isPdfActive)
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }

    @Test
    fun timeoutDuringPageAdvanceReleasesBothPlayerAndGapLock() {
        val gate = CompletableDeferred<PdfSpeechPage?>()
        val first = pdfPage("First page.")
        val request = takeRequest("preview:timeout", 1, 1, 2, first) { gate.await() }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)
        awaitEvent("gap-release")
        every { voices[0].isAdvancing } returns true
        callbacks[0].onChapterDone()
        awaitEvent("gap-acquire", 2)
        dispatcher.scheduler.advanceTimeBy(StreamGapLock.TIMEOUT_MS + 1)
        dispatcher.scheduler.runCurrent()
        awaitEvent("stopService")
        assertEquals(2, events.count { it == "gap-release" })
        assertEquals(1, events.count { it == "release:0" })
        assertFalse(s.isPdfActive)
        assertTrue(PdfSpeechBridge.state.value?.error?.contains("timed out") == true)
        gate.complete(first)
        assertEquals(1, voices.size)
    }

    @Test
    fun initialFocusRefusalReleasesGapAndReportsFailure() {
        voiceSpeaking = false
        val request = takeRequest("preview:no-focus", 1, 1, 1, pdfPage("First.")) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitEvent("stopService")
        assertFalse(s.isPdfActive)
        assertEquals("Audio focus unavailable.", PdfSpeechBridge.state.value?.error)
        assertEquals(1, events.count { it == "gap-release" })
        assertEquals(1, events.count { it == "release:0" })
    }

    @Test
    fun refusedFocusOnAdvanceRetainsAudiblePositionUntilResume() {
        val request = takeRequest("preview:focus", 1, 1, 2, pdfPage("First.")) { pdfPage("Second.") }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitEvent("gap-release")
        callbacks.first().onSidChanged(1)
        awaitUntil { PdfSpeechBridge.state.value?.speaking?.page == 1 }
        voiceSpeaking = false
        every { voices.first().isAdvancing } returns true
        callbacks.first().onChapterDone()
        awaitEvent("gap-release", 2)
        assertTrue(s.isPdfActive)
        assertEquals(1, PdfSpeechBridge.state.value?.speaking?.page)
        callbacks.last().onSidChanged(1)
        awaitUntil { PdfSpeechBridge.state.value?.speaking?.page == 2 }
        callbacks.last().onStopped()
        awaitEvent("stopService")
        assertNull(PdfSpeechBridge.state.value)
    }

    @Test
    fun factoryLoadAttachAndPlayExceptionsCloseExactlyOneDriverAndFailPreview() {
        val s = session()
        for (stage in Failure.values()) {
            failure = stage
            events.clear()
            val request = takeRequest("preview:$stage", 1, 1, 1, pdfPage("One.")) { null }
            s.startPdfSpeech(request, host.nextLoadGeneration())
            assertFalse(s.isPdfActive)
            assertTrue(host.attached === host.rendered)
            assertEquals("Could not prepare PDF speech.", PdfSpeechBridge.state.value?.error)
            assertEquals(1, events.count { it == "shutdown" })
            assertEquals(1, events.count { it == "gap-release" })
            assertEquals(1, events.count { it == "stopService" })
        }
    }

    @Test
    fun timeoutBeforeFirstCallbackOffersPlayWithoutPublishingUnaudibleText() {
        val request = takeRequest("preview:watchdog", 1, 1, 1, pdfPage("One.")) { null }
        val s = session()
        s.startPdfSpeech(request, host.loadGeneration)
        awaitAttached(1)
        assertTrue(PdfSpeechBridge.state.value!!.preparing)
        val last = PdfSpeechBridge.lastAudible.value
        callbacks.single().onSpeechTimeout(1)
        val paused = PdfSpeechBridge.state.value!!
        assertFalse(paused.preparing)
        assertTrue(paused.hasControls)
        assertTrue(paused.retryAvailable)
        assertNull(paused.speaking)
        assertEquals(last, PdfSpeechBridge.lastAudible.value)
        assertTrue(host.attached === players.single())
        callbacks.single().onSidChanged(1)
        assertFalse(PdfSpeechBridge.state.value!!.retryAvailable)
        assertEquals(1, PdfSpeechBridge.state.value?.speaking?.sid)
        coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
    }
}
