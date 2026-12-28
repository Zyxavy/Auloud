package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.ProgressRepository
import app.auloud.player.reader.PdfGlyph
import app.auloud.player.reader.PdfSelection
import app.auloud.player.reader.PdfViewport
import app.auloud.player.storage.FakeSharedPreferences
import app.auloud.player.tts.StreamTtsDriver
import app.auloud.player.tts.TtsRole
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * WP25 (PDF6): persisted last audible PDF preview sentence keyed by preview session
 * identity, explicit verified resume after process death without auto-start, and
 * stop/reselect behavior on mismatch.
 */
@UnstableApi
@OptIn(ExperimentalCoroutinesApi::class)
class PdfSpeechResumeTest {

    private var activeRequest: PdfSpeechRequest? = null

    @Before
    fun setUp() {
        PdfSpeechBridge.attachStore(null)
    }

    @After
    fun tearDown() {
        activeRequest?.let { PdfSpeechBridge.clear(it) }
        activeRequest = null
        PdfSpeechBridge.attachStore(null)
    }

    private fun lineGlyphs(
        text: String,
        left: Float = 0.08f,
        top: Float = 0.10f,
        charWidth: Float = 0.012f,
        height: Float = 0.02f,
        trailingNewline: Boolean = false
    ): List<PdfGlyph> {
        val out = ArrayList<PdfGlyph>(text.length + 1)
        var x = left
        for (ch in text) {
            out.add(PdfGlyph(ch.toString(), x, top, x + charWidth, top + height))
            x += charWidth
        }
        if (trailingNewline) out.add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
        return out
    }

    private fun selection(text: String): PdfSelection = PdfSelection(lineGlyphs(text))

    private fun page(text: String): PdfSpeechPage = checkNotNull(PdfSpeechPage.from(selection(text)))

    @Test
    fun persistsLastAudibleSentenceOnlyAfterServiceCallbacksAndIgnoresPrefetch() = runBlocking {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val firstText = "Skip opening line. Audible sentence on twenty."
        val nextText = "Prefetched twenty one sentence."
        val first = page(firstText)
        val next = page(nextText)
        val aheadLoaded = CompletableDeferred<Int>()
        val request = PdfSpeechRequest("preview:session-1", 20, 2, 30, first) { number ->
            aheadLoaded.complete(number)
            next
        }
        activeRequest = request

        // Offering, taking, and prefetching must not persist listening progress.
        val token = PdfSpeechBridge.offer(request)
        assertNull(store.load())
        assertSame(request, PdfSpeechBridge.take(token))
        assertNull(store.load())
        assertSame(first, request.load(20))
        assertEquals(21, withTimeout(3_000) { aheadLoaded.await() })
        assertNull(store.load())
        assertNull(PdfSpeechBridge.lastAudible.value)

        // Mismatched callback text does not persist.
        PdfSpeechBridge.publish(request, 20, 2, "Different page text.")
        assertNull(store.load())

        // Service callback for audible sentence persists exact identity.
        PdfSpeechBridge.publish(request, 20, 2, first.text)
        val saved20 = requireNotNull(store.loadFor("preview:session-1"))
        assertEquals(20, saved20.page)
        assertEquals(2, saved20.sid)
        assertEquals(30, saved20.pageCount)
        assertEquals(first.ranges[1].first, saved20.rangeStart)
        assertEquals(first.ranges[1].last, saved20.rangeEnd)
        assertEquals(saved20, PdfSpeechBridge.lastAudible.value)

        // Loading page 21 ahead of playback does not advance saved listening progress.
        assertSame(next, request.load(21))
        assertEquals(saved20, store.loadFor("preview:session-1"))

        // Service callback on page 21 advances the single persisted record.
        PdfSpeechBridge.publish(request, 21, 1, next.text)
        val saved21 = requireNotNull(store.loadFor("preview:session-1"))
        assertEquals(21, saved21.page)
        assertEquals(1, saved21.sid)
        assertEquals(saved21, PdfSpeechBridge.lastAudible.value)

        // Late callback from an obsolete request cannot overwrite the current record.
        val stale = PdfSpeechRequest("preview:stale", 1, 1, 5, page("Stale line.")) { null }
        try {
            PdfSpeechBridge.publish(stale, 1, 1, "Stale line.")
            assertEquals(saved21, store.load())
        } finally {
            stale.close()
        }
    }

    @Test
    fun storesNoRawTextAndKeepsOnlyOneCurrentRecord() {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val secretFirst = "Confidential account number 987654321. Private medical diagnosis alpha."
        val firstPage = page(secretFirst)
        val req1 = PdfSpeechRequest("preview:doc-a", 4, 2, 12, firstPage) { null }
        activeRequest = req1
        PdfSpeechBridge.take(PdfSpeechBridge.offer(req1))
        PdfSpeechBridge.publish(req1, 4, 2, firstPage.text)

        val entriesAfterFirst = prefs.all
        assertTrue(entriesAfterFirst.isNotEmpty())
        val rawFragments = listOf("Confidential", "987654321", "Private", "diagnosis", "alpha")
        for ((key, value) in entriesAfterFirst) {
            val serialized = "$key=$value"
            for (fragment in rawFragments) {
                assertFalse("Prefs must not store raw text: $serialized", serialized.contains(fragment))
            }
        }
        val keyCount = entriesAfterFirst.size

        // Speaking a second preview session replaces the single stored record.
        val secretSecond = "Second secret document text."
        val secondPage = page(secretSecond)
        val req2 = PdfSpeechRequest("preview:doc-b", 9, 1, 20, secondPage) { null }
        activeRequest = req2
        PdfSpeechBridge.take(PdfSpeechBridge.offer(req2))
        PdfSpeechBridge.publish(req2, 9, 1, secondPage.text)

        assertNull(store.loadFor("preview:doc-a"))
        val loadedB = requireNotNull(store.loadFor("preview:doc-b"))
        assertEquals(9, loadedB.page)
        assertEquals(1, loadedB.sid)
        assertEquals(keyCount, prefs.all.size)
        for ((key, value) in prefs.all) {
            assertFalse("$key=$value".contains("Second"))
            assertFalse("$key=$value".contains("secret"))
        }
    }

    @Test
    fun survivesClearFailureAndSimulatedProcessDeathWithoutAutoStart() {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val page12 = page("Opening sentence. Resumable target sentence.")
        val request = PdfSpeechRequest("preview:death-test", 12, 2, 40, page12) { null }
        activeRequest = request
        PdfSpeechBridge.take(PdfSpeechBridge.offer(request))
        PdfSpeechBridge.publish(request, 12, 2, page12.text)
        val expected = requireNotNull(store.loadFor("preview:death-test"))

        // Failure keeps persisted record intact.
        PdfSpeechBridge.failed(request, "Audio focus unavailable.")
        assertEquals("Audio focus unavailable.", PdfSpeechBridge.state.value?.error)
        assertEquals(expected, store.loadFor("preview:death-test"))
        assertEquals(
            expected,
            pdfPreviewResumeCandidate("preview:death-test", PdfSpeechBridge.state.value, PdfSpeechBridge.lastAudible.value)
        )

        // Stop/clear keeps persisted record intact.
        val req2 = PdfSpeechRequest("preview:death-test", 12, 2, 40, page12) { null }
        activeRequest = req2
        PdfSpeechBridge.take(PdfSpeechBridge.offer(req2))
        assertNull(
            pdfPreviewResumeCandidate("preview:death-test", PdfSpeechBridge.state.value, PdfSpeechBridge.lastAudible.value)
        )
        PdfSpeechBridge.clear(req2)
        activeRequest = null
        assertNull(PdfSpeechBridge.state.value)
        assertEquals(expected, store.loadFor("preview:death-test"))

        // Simulate full process death: detach in-memory bridge, then attach a fresh store over the same prefs.
        PdfSpeechBridge.attachStore(null)
        assertNull(PdfSpeechBridge.state.value)
        assertNull(PdfSpeechBridge.lastAudible.value)

        val freshStore = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(freshStore)

        // Restored for explicit resume without auto-starting playback.
        assertNull(PdfSpeechBridge.state.value)
        assertEquals(expected, PdfSpeechBridge.persistedFor("preview:death-test"))
        assertNull(PdfSpeechBridge.persistedFor("preview:different-session"))
        assertEquals(
            expected,
            pdfPreviewResumeCandidate("preview:death-test", PdfSpeechBridge.state.value, PdfSpeechBridge.lastAudible.value)
        )
    }

    @Test
    fun rejectsCorruptedOrIncompletePrefsRecords() {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        val valid = requireNotNull(
            pdfSpeechResumeRecord("preview:valid", 10, PdfSpeaking(3, 1, "Hello world.", 0..11))
        )
        store.save(valid)
        assertEquals(valid, store.load())

        // Wrong format version.
        prefs.edit().putInt("version", 99).apply()
        assertNull(store.load())

        // Restore valid, then corrupt hash length.
        store.save(valid)
        prefs.edit().putString("page_hash", "not-a-sha256").apply()
        assertNull(store.load())

        // Restore valid, then set out-of-range page.
        store.save(valid)
        prefs.edit().putInt("page", 11).apply()
        assertNull(store.load())

        // Restore valid, then invert sentence range.
        store.save(valid)
        prefs.edit().putInt("range_start", 8).putInt("range_end", 3).apply()
        assertNull(store.load())

        // Restore valid, then blank session id.
        store.save(valid)
        prefs.edit().putString("session_id", "   ").apply()
        assertNull(store.load())

        // Restore valid, then corrupt type of stored field.
        store.save(valid)
        prefs.edit().putString("page", "not-an-int").apply()
        assertNull(store.load())
    }

    @Test
    fun resumesExactRepeatedSentenceIndependentlyOfViewport() = runBlocking {
        val prefs = FakeSharedPreferences()
        val viewportPrefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val repeatedText = "Harbor log 24. Harbor log 24. Harbor log 24."
        val page24Selection = selection(repeatedText)
        val page24 = checkNotNull(PdfSpeechPage.from(page24Selection))
        assertEquals(3, page24.sentences.size)

        // Persist third occurrence on page 24, while viewport sits on page 2.
        val initialReq = PdfSpeechRequest("preview:harbor", 24, 3, 50, page24) { null }
        PdfSpeechBridge.take(PdfSpeechBridge.offer(initialReq))
        PdfSpeechBridge.publish(initialReq, 24, 3, page24.text)
        PdfSpeechBridge.clear(initialReq)

        viewportPrefs.edit().putString("preview:harbor", PdfViewport(page = 2, following = false).encode()).apply()
        val saved = requireNotNull(store.loadFor("preview:harbor"))
        assertEquals(24, saved.page)
        assertEquals(3, saved.sid)

        val extractedPages = CopyOnWriteArrayList<Int>()
        var startedToken: String? = null
        val outcome = resumePdfSpeech(
            sessionId = "preview:harbor",
            record = saved,
            readPageCount = { 50 },
            extractSelection = { number ->
                extractedPages.add(number)
                assertEquals(24, number)
                selection(repeatedText)
            },
            extractPage = { null },
            startService = { token ->
                startedToken = token
                true
            }
        )

        assertEquals(PdfSpeechResumeOutcome.Started, outcome)
        assertEquals(listOf(24), extractedPages.toList())
        assertNotNull(startedToken)
        // Viewport prefs remain completely untouched by speech resume persistence/verification.
        assertEquals(
            2,
            PdfViewport.restore(viewportPrefs.getString("preview:harbor", null), null, null).page
        )

        val resumedRequest = checkNotNull(PdfSpeechBridge.take(startedToken!!))
        activeRequest = resumedRequest
        assertEquals("preview:harbor", resumedRequest.id)
        assertEquals(24, resumedRequest.page)
        assertEquals(3, resumedRequest.sid)
        assertEquals(50, resumedRequest.pageCount)
        val audible = requireNotNull(resumedRequest.audible(24, 3, page24.text))
        assertEquals(page24.ranges[2], audible.range)
        assertEquals("Harbor log 24.", audible.text.substring(audible.range))
    }

    @Test
    fun stopsAndClearsRecordOnPageTextIdentityMismatch() = runBlocking {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val original = page("First sentence. Target sentence.")
        val req = PdfSpeechRequest("preview:mismatch-page", 5, 2, 10, original) { null }
        PdfSpeechBridge.take(PdfSpeechBridge.offer(req))
        PdfSpeechBridge.publish(req, 5, 2, original.text)
        PdfSpeechBridge.clear(req)

        val saved = requireNotNull(store.loadFor("preview:mismatch-page"))
        var serviceStarted = false
        // Same target sentence and range, but earlier sentence on the page changed.
        val outcome = resumePdfSpeech(
            sessionId = "preview:mismatch-page",
            record = saved,
            readPageCount = { 10 },
            extractSelection = { selection("Other sentence. Target sentence.") },
            extractPage = { null },
            startService = {
                serviceStarted = true
                true
            }
        )

        assertTrue(outcome is PdfSpeechResumeOutcome.Mismatch)
        assertFalse(serviceStarted)
        assertNull(store.load())
        assertNull(PdfSpeechBridge.lastAudible.value)
    }

    @Test
    fun stopsAndClearsRecordOnExactSentenceRangeOrHashMismatch() = runBlocking {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val text = "First sentence. Second sentence."
        val original = page(text)
        val tampered = PdfSpeechResumeRecord(
            sessionId = "preview:mismatch-sent",
            page = 5,
            sid = 2,
            pageCount = 10,
            rangeStart = original.ranges[1].first,
            rangeEnd = original.ranges[1].last,
            pageHash = sha256Hex(original.text),
            sentenceHash = sha256Hex("Wrong sentence.")
        )
        store.save(tampered)
        PdfSpeechBridge.attachStore(store)

        var serviceStarted = false
        val outcome = resumePdfSpeech(
            sessionId = "preview:mismatch-sent",
            record = tampered,
            readPageCount = { 10 },
            extractSelection = { selection(text) },
            extractPage = { null },
            startService = {
                serviceStarted = true
                true
            }
        )

        assertTrue(outcome is PdfSpeechResumeOutcome.Mismatch)
        assertFalse(serviceStarted)
        assertNull(store.load())
        assertNull(PdfSpeechBridge.lastAudible.value)
    }

    @Test
    fun stopsAndClearsRecordOnPageCountBlankPageOrUncertainOrderMismatch() = runBlocking {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        val text = "Verified sentence."
        val baseRecord = requireNotNull(
            pdfSpeechResumeRecord("preview:mismatch-cases", 5, PdfSpeaking(5, 1, text, 0..text.lastIndex))
        )

        // 1. Page count changed (replaced PDF).
        store.save(baseRecord)
        PdfSpeechBridge.attachStore(store)
        var started = false
        val countMismatch = resumePdfSpeech(
            sessionId = "preview:mismatch-cases",
            record = baseRecord,
            readPageCount = { 6 },
            extractSelection = { selection(text) },
            extractPage = { null },
            startService = { started = true; true }
        )
        assertTrue(countMismatch is PdfSpeechResumeOutcome.Mismatch)
        assertFalse(started)
        assertNull(store.load())

        // 2. Blank / scanned page.
        store.save(baseRecord)
        PdfSpeechBridge.attachStore(store)
        val blankMismatch = resumePdfSpeech(
            sessionId = "preview:mismatch-cases",
            record = baseRecord,
            readPageCount = { 5 },
            extractSelection = { PdfSelection(emptyList()) },
            extractPage = { null },
            startService = { started = true; true }
        )
        assertTrue(blankMismatch is PdfSpeechResumeOutcome.Mismatch)
        assertFalse(started)
        assertNull(store.load())

        // 3. Uncertain multi-column reading order.
        store.save(baseRecord)
        PdfSpeechBridge.attachStore(store)
        val columns = PdfSelection(buildList {
            addAll(lineGlyphs("Left column.", left = 0.05f, top = 0.10f, trailingNewline = true))
            addAll(lineGlyphs("Right column.", left = 0.55f, top = 0.10f, trailingNewline = false))
        })
        assertTrue(columns.uncertain)
        val uncertainMismatch = resumePdfSpeech(
            sessionId = "preview:mismatch-cases",
            record = baseRecord,
            readPageCount = { 5 },
            extractSelection = { columns },
            extractPage = { null },
            startService = { started = true; true }
        )
        assertTrue(uncertainMismatch is PdfSpeechResumeOutcome.Mismatch)
        assertFalse(started)
        assertNull(store.load())
    }

    @Test
    fun keepsSavedRecordOnStorageLossAndDeniedServiceStartForRetry() = runBlocking {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val text = "Recoverable sentence."
        val original = page(text)
        val req = PdfSpeechRequest("preview:recover", 3, 1, 10, original) { null }
        PdfSpeechBridge.take(PdfSpeechBridge.offer(req))
        PdfSpeechBridge.publish(req, 3, 1, original.text)
        PdfSpeechBridge.clear(req)
        val saved = requireNotNull(store.loadFor("preview:recover"))

        // Storage loss during page count read preserves saved record.
        val ioFailure = resumePdfSpeech(
            sessionId = "preview:recover",
            record = saved,
            readPageCount = { throw IOException("SD card removed") },
            extractSelection = { error("must not extract when pageCount fails") },
            extractPage = { null },
            startService = { error("must not start service on IO error") }
        )
        assertTrue(ioFailure is PdfSpeechResumeOutcome.Unavailable)
        assertEquals(saved, store.loadFor("preview:recover"))

        // Restricted access preserves saved record.
        val securityFailure = resumePdfSpeech(
            sessionId = "preview:recover",
            record = saved,
            readPageCount = { 10 },
            extractSelection = { throw SecurityException("Permission revoked") },
            extractPage = { null },
            startService = { error("must not start service on SecurityException") }
        )
        assertTrue(securityFailure is PdfSpeechResumeOutcome.Unavailable)
        assertEquals(saved, store.loadFor("preview:recover"))

        // Denied service start discards pending token and preserves saved record for retry.
        var deniedToken: String? = null
        val denied = resumePdfSpeech(
            sessionId = "preview:recover",
            record = saved,
            readPageCount = { 10 },
            extractSelection = { selection(text) },
            extractPage = { null },
            startService = { token ->
                deniedToken = token
                false
            }
        )
        assertTrue(denied is PdfSpeechResumeOutcome.Denied)
        assertNotNull(deniedToken)
        assertNull(PdfSpeechBridge.take(deniedToken!!))
        assertEquals(saved, store.loadFor("preview:recover"))

        // Subsequent explicit retry succeeds once service start is allowed.
        var retryToken: String? = null
        val retried = resumePdfSpeech(
            sessionId = "preview:recover",
            record = saved,
            readPageCount = { 10 },
            extractSelection = { selection(text) },
            extractPage = { null },
            startService = { token ->
                retryToken = token
                true
            }
        )
        assertEquals(PdfSpeechResumeOutcome.Started, retried)
        val taken = checkNotNull(PdfSpeechBridge.take(retryToken!!))
        activeRequest = taken
        assertEquals(3, taken.page)
        assertEquals(1, taken.sid)
    }

    @Test
    fun supersededResumeWhenPreviewInvalidatedOrSpeechActiveDoesNotStart() = runBlocking {
        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val text = "Guarded sentence."
        val saved = requireNotNull(
            pdfSpeechResumeRecord("preview:guard", 8, PdfSpeaking(2, 1, text, 0..text.lastIndex))
        )
        store.save(saved)
        PdfSpeechBridge.attachStore(store)

        var started = false
        val invalidated = resumePdfSpeech(
            sessionId = "preview:guard",
            record = saved,
            readPageCount = { 8 },
            extractSelection = { selection(text) },
            extractPage = { null },
            runIfValid = { /* preview was invalidated during verification */ },
            startService = { started = true; true }
        )
        assertEquals(PdfSpeechResumeOutcome.Superseded, invalidated)
        assertFalse(started)
        assertEquals(saved, store.loadFor("preview:guard"))

        val alreadyActive = resumePdfSpeech(
            sessionId = "preview:guard",
            record = saved,
            readPageCount = { 8 },
            extractSelection = { selection(text) },
            extractPage = { null },
            isAlreadyActive = { true },
            startService = { started = true; true }
        )
        assertEquals(PdfSpeechResumeOutcome.Superseded, alreadyActive)
        assertFalse(started)
        assertEquals(saved, store.loadFor("preview:guard"))
    }

    @Test
    fun streamSessionCallbacksPersistAcrossPagesAndSurviveStopAndDestroy() {
        mockkStatic(Log::class)
        every { Log.i(any<String>(), any<String>()) } returns 0
        every { Log.d(any<String>(), any<String>()) } returns 0
        every { Log.w(any<String>(), any<String>()) } returns 0

        val prefs = FakeSharedPreferences()
        val store = PrefsPdfSpeechResumeStore(prefs)
        PdfSpeechBridge.attachStore(store)

        val scope = CoroutineScope(UnconfinedTestDispatcher())
        val callbacks = CopyOnWriteArrayList<StreamPlayerCallbacks>()
        val voices = CopyOnWriteArrayList<StreamVoice>()
        val events = CopyOnWriteArrayList<String>()
        val repo = mockk<ProgressRepository> {
            coEvery { save(any(), any(), any(), any()) } returns Result.success(Unit)
        }
        val saver = ProgressSaver(CoroutineScope(UnconfinedTestDispatcher()), repo, { 0L }, {}, {})
        val host = object : StreamHost {
            override val currentBookId: String? = null
            override val loadedBookId: String? = null
            override val manifest: Manifest? = null
            override val bundlePath: String? = null
            override var loadGeneration = 0
            private var attached: Player? = null
            override val sessionPlayer: Player? get() = attached
            override fun nextLoadGeneration() = ++loadGeneration
            override fun renderedChapterPosOrZero() = 0
            override fun playRenderedChapter(chapterPos: Int, startMs: Long) = false
            override fun clearPendingStreamChapter() = Unit
            override fun setSessionPlayer(player: Player) {
                attached = player
                events += "attach"
            }
            override fun pauseRendered() = Unit
            override fun attachRenderedPaused() {
                attached = null
            }
            override fun loadBook(bookId: String) = Unit
            override fun abandonLoadedBook() = Unit
            override fun stopService() {
                events += "stopService"
            }
        }
        val selectionMock = mockk<StreamSelection>()
        val session = StreamSession(
            scope = scope,
            host = host,
            saver = saver,
            streamGap = StreamGapLock({}, {}),
            buildChapter = { _, _, _, _ -> error("unexpected bundle build") },
            voiceFactory = { _, _, cb ->
                callbacks += cb
                val player = mockk<Player>(relaxed = true)
                val voice = mockk<StreamVoice>(relaxed = true) {
                    every { asPlayer() } returns player
                    every { load(any()) } returns true
                    every { isSpeaking } returns true
                    every { currentSid } returns MutableStateFlow(1)
                }
                voices += voice
                voice
            },
            isRenderRunning = { false },
            sendRenderPause = {},
            sendRenderResume = {},
            buildPdfPage = { page, pageNumber, pageCount, startSid ->
                val resolvedSid = page.sentences.firstOrNull { it.sid == startSid }?.sid
                    ?: page.sentences.first().sid
                PdfStreamBuildResult.Ready(
                    BuiltStream(
                        mockk<StreamTtsDriver>(relaxed = true),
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
                        selectionMock,
                    )
                )
            }
        )

        fun awaitUntil(cond: () -> Boolean) {
            val end = System.currentTimeMillis() + 5_000
            while (!cond()) {
                check(System.currentTimeMillis() < end) { "timeout; events=$events" }
                Thread.sleep(5)
            }
        }

        try {
            val page20 = page("Intro sentence. Spoken sentence twenty.")
            val page22 = page("Page twenty two sentence one. Page twenty two sentence two.")
            val request = PdfSpeechRequest("preview:stream-persist", 20, 2, 25, page20) { number ->
                when (number) {
                    21 -> null
                    22 -> page22
                    else -> null
                }
            }
            val taken = checkNotNull(PdfSpeechBridge.take(PdfSpeechBridge.offer(request)))
            activeRequest = taken

            session.startPdfSpeech(taken, host.loadGeneration)
            awaitUntil { events.count { it == "attach" } == 1 }
            // Attached but no utterance callback yet: nothing persisted.
            assertNull(store.load())

            callbacks[0].onSidChanged(2)
            awaitUntil { store.loadFor("preview:stream-persist")?.let { it.page == 20 && it.sid == 2 } == true }

            // Paused seek does not advance saved audible progress until spoken.
            callbacks[0].onPausedSeek(1)
            assertEquals(2, store.loadFor("preview:stream-persist")?.sid)

            // Advance across blank page 21 to page 22; before sid callback on page 22, page 20 remains saved.
            every { voices[0].isAdvancing } returns true
            callbacks[0].onChapterDone()
            awaitUntil { events.count { it == "attach" } == 2 }
            assertEquals(20, store.loadFor("preview:stream-persist")?.page)

            callbacks[1].onSidChanged(2)
            awaitUntil { store.loadFor("preview:stream-persist")?.let { it.page == 22 && it.sid == 2 } == true }

            // Service destroy clears active bridge status while keeping persisted record for explicit resume.
            session.endGapAndReleaseDeferred()
            assertNull(PdfSpeechBridge.state.value)
            val persisted = requireNotNull(store.loadFor("preview:stream-persist"))
            assertEquals(22, persisted.page)
            assertEquals(2, persisted.sid)
            assertEquals(25, persisted.pageCount)
            assertTrue(page22.matchesRecord(persisted))
            coVerify(exactly = 0) { repo.save(any(), any(), any(), any()) }
        } finally {
            runBlocking { withTimeout(5_000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            unmockkStatic(Log::class)
            StreamSidMonitor.clear()
            SkipNoticeMonitor.clear()
        }
    }
}
