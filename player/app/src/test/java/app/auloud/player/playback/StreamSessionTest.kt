package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.ProgressRepository
import app.auloud.player.tts.StreamTtsDriver
import app.auloud.player.tts.TtsRole
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The hand-offs the service split must keep: generation checks, the
 * deferred advancing player released only after the next one attaches,
 * the gap lock end points and the failure gate.
 */
@UnstableApi
@OptIn(ExperimentalCoroutinesApi::class)
class StreamSessionTest {

    private val events = CopyOnWriteArrayList<String>()
    private var chapterList: List<ChapterInfo> = emptyList()
    private val manifest = mockk<Manifest> { every { chapters } answers { chapterList } }

    private fun chapter(i: Int, rendered: Boolean) = mockk<ChapterInfo> {
        every { index } returns i
        every { audio } returns if (rendered) "audio/$i.m4a" else ""
        every { durationMs } returns if (rendered) 1_000L else null
    }

    private inner class FakeHost : StreamHost {
        override var currentBookId: String? = "b"
        override var loadedBookId: String? = "b"
        override val manifest: Manifest? get() = this@StreamSessionTest.manifest
        override var bundlePath: String? = "/b"
        override var loadGeneration = 0
        var advanceResult = true
        var attached: Player? = null
        override val sessionPlayer: Player? get() = attached
        var renderedPos = 0
        var playRenderedResult = true
        override fun renderedChapterPosOrZero() = renderedPos
        override fun playRenderedChapter(chapterPos: Int, startMs: Long): Boolean {
            events += if (startMs == 0L) "playRendered:$chapterPos" else "playRendered:$chapterPos@$startMs"
            return playRenderedResult
        }
        override fun clearPendingStreamChapter() { events += "clearPending" }
        override fun nextLoadGeneration() = ++loadGeneration
        override fun setSessionPlayer(player: Player) {
            events += "attach:${System.identityHashCode(player)}"
        }
        override fun pauseRendered() { events += "pauseRendered" }
        override fun attachRenderedPaused() { events += "attachRenderedPaused" }
        override fun loadBook(bookId: String) { events += "loadBook:$bookId" }
        override fun abandonLoadedBook() { events += "abandon" }
        override fun stopService() { events += "stopService" }
    }

    private val host = FakeHost()
    private val gap = StreamGapLock({ events += "gap-acquire" }, { events += "gap-release" })
    private val repo = mockk<ProgressRepository> {
        coEvery { save(any(), any(), any(), any()) } returns Result.success(Unit)
    }
    private val saver = ProgressSaver(
        CoroutineScope(UnconfinedTestDispatcher()), repo, { 0L }, {}, {}
    )
    private val callbacks = mutableListOf<StreamPlayerCallbacks>()
    private val voices = mutableListOf<StreamVoice>()
    private val players = mutableListOf<Player>()
    private var builds = 0
    private val selection = mockk<StreamSelection>()
    private var buildGate: CompletableDeferred<Unit>? = null
    private var buildResult: Boolean = true

    private fun newDriver(): StreamTtsDriver = mockk(relaxed = true) {
        every { shutdown() } answers { events += "shutdown" }
    }

    private val scope = CoroutineScope(UnconfinedTestDispatcher())

    private fun session() = StreamSession(
        scope = scope,
        host = host,
        saver = saver,
        streamGap = gap,
        buildChapter = { _, _, chapterPos, sid ->
            if (sid != null) events += "build:$chapterPos@$sid"
            builds++
            buildGate?.takeIf { builds == 2 }?.await()
            if (!buildResult) null else BuiltStream(
                newDriver(),
                StreamChapterInput(
                    sentences = emptyList(), startSid = 1, voiceNames = emptyMap<TtsRole, String>(),
                    speeds = emptyMap(), volumes = emptyMap(), pausesAfterSid = emptyMap(),
                    title = "t", bookTitle = "bt"
                ),
                selection
            )
        },
        voiceFactory = { _, _, cb ->
            callbacks += cb
            val player = mockk<Player>(relaxed = true)
            players += player
            val index = voices.size
            val voice = mockk<StreamVoice>(relaxed = true) {
                every { asPlayer() } returns player
                every { load(any()) } returns true
                every { isSpeaking } returns true
                every { currentSid } returns MutableStateFlow(5)
                every { release() } answers { events += "release:$index" }
            }
            voices += voice
            voice
        },
        isRenderRunning = { false },
        sendRenderPause = {},
        sendRenderResume = {},
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0
        StreamSidMonitor.opened("b")
        StreamSidMonitor.clear()
        SkipNoticeMonitor.clear()
    }

    @After
    fun tearDown() {
        // In-flight starts finish while Log is still mocked, so none can fail after the test.
        runBlocking { withTimeout(5_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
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

    private fun awaitUntil(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timeout; saw $events" }
            Thread.sleep(5)
        }
    }

    private fun attachEvent(i: Int) = "attach:${System.identityHashCode(players[i])}"

    private fun awaitAttached(count: Int) {
        val end = System.currentTimeMillis() + 5_000
        while (events.count { it.startsWith("attach:") } < count) {
            check(System.currentTimeMillis() < end) { "timeout waiting for attach; saw $events" }
            Thread.sleep(5)
        }
    }

    @Test
    fun voiceChangeDropsQueuedSpeechAndIgnoresOldChapterCompletion() {
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        s.invalidateVoices(selection)
        assertEquals("b", s.streamBookId)
        s.invalidateVoices()
        callbacks.first().onChapterDone()
        awaitEvent("release:0")
        awaitEvent("abandon")
        assertEquals(null, s.streamBookId)
        assertEquals(null, s.streamPlayer)
        assertEquals(1, builds)
        assertFalse("gap-acquire" in events)
    }

    @Test
    fun advancingPlayerIsReleasedOnlyAfterTheNextOneAttaches() {
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        every { voices[0].isAdvancing } returns true
        buildGate = CompletableDeferred()
        s.startStreamChapter("b", 1, null, host.loadGeneration, stopOnRefusal = false)
        verify(exactly = 1) { voices[0].retireSystemSpeech() }
        verify(exactly = 0) { voices[0].release() }
        buildGate!!.complete(Unit)
        awaitEvent("release:0")
        val attaches = events.filter { it.startsWith("attach:") }
        assertEquals(2, attaches.size)
        assertEquals(attachEvent(1), attaches[1])
        assertEquals(events.indexOf(attachEvent(1)) < events.indexOf("release:0"), true)
    }

    @Test
    fun aStaleGenerationShutsTheBuiltDriverDownAndAttachesNothing() {
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration + 1, stopOnRefusal = false)
        awaitEvent("shutdown")
        assertEquals(0, voices.size)
        assertEquals(null, s.streamPlayer)
    }

    @Test
    fun aRefusedStartEndsTheGapAndOnlyAbandonsWhenAsked() {
        buildResult = false
        val s = session()
        gap.begin()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitEvent("gap-release")
        awaitUntil { s.streamBookId == null }
        assertFalse("abandon" in events)

        gap.begin()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = true)
        awaitEvent("abandon")
        awaitEvent("gap-release", 2)
    }

    @Test
    fun aStartForAnotherLoadedBookIsSkipped() {
        val s = session()
        host.loadedBookId = "other"
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        assertEquals(0, builds)
        assertEquals(null, s.streamBookId)
    }

    @Test
    fun failureReloadsOnceThenTheGateStopsIt() {
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        callbacks[0].onStreamFailed()
        assertEquals(1, events.count { it == "loadBook:b" })
        assertEquals(PlaybackService.STREAM_FAILED_MESSAGE, SkipNoticeMonitor.consume())
        // The failed stream is gone: its late callback is dropped.
        callbacks[0].onStreamFailed()
        assertEquals(1, events.count { it == "loadBook:b" })

        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(2)
        callbacks[1].onStreamFailed()
        assertEquals(1, events.count { it == "loadBook:b" })
    }

    @Test
    fun chapterDoneKeepsTheGapWhenAdvancingAndEndsItAtTheBookEnd() {
        chapterList = listOf(chapter(1, false), chapter(2, false))
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        // The real player reports advancing once its chapter is done.
        every { voices[0].isAdvancing } returns true
        host.attached = players[0]
        callbacks[0].onChapterDone()
        assertEquals(listOf("gap-acquire"), events.filter { it.startsWith("gap-") })
        verify(exactly = 0) { voices[0].finishAdvance() }

        // The advance started chapter 1 (its player is the second voice); it is the last.
        awaitAttached(2)
        awaitUntil { s.streamChapterPos == 1 }
        host.attached = players[1]
        callbacks[1].onChapterDone()
        assertEquals(1, events.count { it == "gap-release" })
        verify(exactly = 1) { voices[1].finishAdvance() }
    }

    @Test
    fun advanceIsRefusedWhileABookLoads() {
        chapterList = listOf(chapter(1, false), chapter(2, false))
        host.loadedBookId = "other"
        assertFalse(session().advanceChapter(1))
    }

    @Test
    fun advanceStopsAtTheBookEnds() {
        chapterList = listOf(chapter(1, true), chapter(2, true))
        host.renderedPos = 1
        assertFalse(session().advanceChapter(1))
        host.renderedPos = 0
        assertFalse(session().advanceChapter(-1))
    }

    @Test
    fun advanceFromRenderedIntoAnUnrenderedChapterPausesRenderedAndStreams() {
        chapterList = listOf(chapter(1, true), chapter(2, false))
        val s = session()
        assertEquals(true, s.advanceChapter(1))
        assertEquals(1, host.loadGeneration)
        awaitAttached(1)
        assertEquals(listOf("pauseRendered", "pauseRendered"), events.filter { it == "pauseRendered" })
        assertEquals(1, s.streamChapterPos)
    }

    @Test
    fun advanceFromTheStreamIntoARenderedChapterStopsItAndPlaysRendered() {
        chapterList = listOf(chapter(1, false), chapter(2, true))
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        host.attached = players[0]
        assertEquals(true, s.advanceChapter(1))
        awaitEvent("release:0")
        assertEquals(1, events.count { it == "playRendered:1" })
        assertEquals(null, s.streamPlayer)
    }

    @Test
    fun advanceReportsFalseWhenTheRenderedTargetIsUnmapped() {
        chapterList = listOf(chapter(1, false), chapter(2, true))
        host.playRenderedResult = false
        val s = session()
        s.startStreamChapter("b", 0, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        host.attached = players[0]
        assertFalse(s.advanceChapter(1))
    }

    @Test
    fun jumpIgnoresOutOfRangeAndRoutesByRenderedState() {
        chapterList = listOf(chapter(1, true), chapter(2, false))
        val s = session()
        s.jumpStreamToChapter(5)
        s.jumpStreamToChapter(-1)
        assertEquals(emptyList<String>(), events)

        s.jumpStreamToChapter(0)
        assertEquals(listOf("clearPending", "playRendered:0"), events)

        events.clear()
        s.jumpStreamToChapter(1)
        awaitAttached(1)
        assertEquals("clearPending", events.first())
        assertEquals(1, s.streamChapterPos)
    }

    @Test
    fun sentenceJumpPassesChapterScopedTimeOrSidToPlayback() {
        chapterList = listOf(chapter(1, true), chapter(2, false))
        val s = session()

        s.jumpStreamToChapter(0, startSid = 6, startMs = 423L)
        assertEquals(listOf("clearPending", "playRendered:0@423"), events)
        s.jumpStreamToChapter(1, startSid = 6)
        awaitAttached(1)
        awaitEvent("build:1@6")
        assertEquals(1, s.streamChapterPos)
    }

    @Test
    fun sidCallbackPublishesOnlyForTheCurrentGeneration() {
        val s = session()
        s.startStreamChapter("b", 2, null, host.loadGeneration, stopOnRefusal = false)
        awaitAttached(1)
        callbacks[0].onSidChanged(9)
        assertEquals(9, StreamSidMonitor.sid)
        s.stopStreamPath(resumeRender = false)
        callbacks[0].onSidChanged(11)
        assertEquals(null, StreamSidMonitor.sid)
        awaitEvent("release:0")
    }
}
