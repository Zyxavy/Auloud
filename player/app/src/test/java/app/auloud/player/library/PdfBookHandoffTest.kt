package app.auloud.player.library

import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressEntity
import app.auloud.player.data.ProgressRepository
import app.auloud.player.ingest.DeviceBookIds
import app.auloud.player.ingest.IngestOutcome
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.ingest.IngestWriter
import app.auloud.player.ingest.PdfBook
import app.auloud.player.playback.PdfSpeaking
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PdfSpeechPage
import app.auloud.player.playback.PdfSpeechRequest
import app.auloud.player.playback.PdfSpeechResumeRecord
import app.auloud.player.playback.PrefsPdfSpeechResumeStore
import app.auloud.player.playback.pdfSpeechResumeRecord
import app.auloud.player.reader.OriginalPdfSource
import app.auloud.player.reader.PdfGlyph
import app.auloud.player.reader.PdfSelection
import app.auloud.player.reader.PdfViewport
import app.auloud.player.storage.FakeSharedPreferences
import app.auloud.player.storage.FileBundleStorage
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP26 (PDF7 #90): unit tests for [PdfBookHandoff] and its [ImportViewModel] wiring.
 *
 * Covers validated fresh device PDF imports, verified duplicates, separate viewport vs
 * last audible speech carry-over, strict byte/hash/session/device-book identity checks,
 * exact unique sentence alignment (including repeated and dialogue-split sentences),
 * preservation of newer existing progress and pre-existing book viewports, live speech
 * non-interruption, durable recent preview handling, and result-screen dismiss updates.
 */
class PdfBookHandoffTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val storage = FileBundleStorage()
    private lateinit var booksRoot: File
    private lateinit var library: FakeLibraryRepository
    private lateinit var progress: FakeProgressRepository
    private lateinit var viewportPrefs: FakeSharedPreferences
    private lateinit var recentPrefs: FakeSharedPreferences
    private lateinit var speechPrefs: FakeSharedPreferences
    private lateinit var speechStore: PrefsPdfSpeechResumeStore
    private var nowMs: Long = 10_000L
    private var activeBridgeRequest: PdfSpeechRequest? = null

    @Before
    fun setUp() {
        booksRoot = temp.newFolder("books")
        nowMs = 10_000L
        library = FakeLibraryRepository { nowMs }
        progress = FakeProgressRepository { nowMs }
        viewportPrefs = FakeSharedPreferences()
        recentPrefs = FakeSharedPreferences()
        speechPrefs = FakeSharedPreferences()
        speechStore = PrefsPdfSpeechResumeStore(speechPrefs)
        PdfSpeechBridge.attachStore(null)
    }

    @After
    fun tearDown() {
        activeBridgeRequest?.let { PdfSpeechBridge.clear(it) }
        activeBridgeRequest = null
        PdfSpeechBridge.attachStore(null)
    }

    private fun handoff(progressRepo: ProgressRepository? = progress) = PdfBookHandoff(
        storage = storage,
        library = library,
        progress = progressRepo,
        viewportPrefs = viewportPrefs,
        recentPrefs = recentPrefs,
        speechResumeStore = speechStore
    )

    private fun writePdfSource(name: String, content: String): Pair<File, String> {
        val file = temp.newFile(name)
        val bytes = ("%PDF-1.4\n$content\n%%EOF\n").toByteArray(Charsets.UTF_8)
        file.writeBytes(bytes)
        return file to bytesSha256Hex(bytes)
    }

    private suspend fun importDevicePdf(
        sourceFile: File,
        pages: Map<Int, String>,
        pageCount: Int,
        title: String = "Harbor Manual"
    ): IngestOutcome.Imported {
        val outcome = IngestPipeline.importPdf(
            pdfFile = sourceFile,
            booksRoot = booksRoot.absolutePath,
            storage = storage,
            library = library,
            clock = { nowMs },
            ioDispatcher = Dispatchers.Unconfined,
            displayName = sourceFile.name,
            openBook = { MapPdfBook(pages, pageCount, title) }
        )
        return outcome as? IngestOutcome.Imported
            ?: throw AssertionError("expected Imported, got $outcome")
    }

    private fun lineGlyphs(
        text: String,
        left: Float = 0.08f,
        top: Float = 0.10f,
        charWidth: Float = 0.010f,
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

    private fun selectionForText(text: String): PdfSelection {
        val paragraphs = text.split("\n\n")
        val glyphs = ArrayList<PdfGlyph>()
        var top = 0.08f
        for ((idx, para) in paragraphs.withIndex()) {
            glyphs.addAll(lineGlyphs(para, top = top))
            if (idx < paragraphs.lastIndex) {
                glyphs.add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
                glyphs.add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
                top += 0.06f
            }
        }
        return PdfSelection(glyphs)
    }

    private fun speechRecordFor(
        sessionId: String,
        pageNumber: Int,
        pageCount: Int,
        pageText: String,
        sentenceSid: Int
    ): Pair<PdfSelection, PdfSpeechResumeRecord> {
        val sel = selectionForText(pageText)
        val speechPage = checkNotNull(PdfSpeechPage.from(sel))
        val range = speechPage.ranges[sentenceSid - 1]
        val speaking = PdfSpeaking(pageNumber, sentenceSid, speechPage.text, range)
        val record = checkNotNull(pdfSpeechResumeRecord(sessionId, pageCount, speaking))
        return sel to record
    }

    private fun seedRecentPreview(rawSessionId: String, page: Int, uri: String = "content://doc/1") {
        recentPrefs.edit()
            .putString("id", rawSessionId)
            .putInt("page", page)
            .putString("uri", uri)
            .putString("name", "harbor.pdf")
            .putString("stamp", "stamp-1")
            .putStringSet("ownedGrants", setOf(uri))
            .apply()
    }

    @Test
    fun freshDevicePdfImport_carriesViewportAndRepeatedSpeechSeparatelyAndClearsRecent() = runBlocking {
        val (sourceFile, sha) = writePdfSource("harbor.pdf", "harbor-v1")
        val repeatedPage = "Harbor log 24. Harbor log 24. Harbor log 24."
        val pages = mapOf(
            1 to "Opening chapter text.",
            24 to repeatedPage,
            42 to "Diagram overview on page forty two."
        )
        val imported = importDevicePdf(sourceFile, pages, pageCount = 50)
        val bookId = imported.report.bookId
        val bundleDir = imported.report.bundleDir
        assertEquals(DeviceBookIds.idForSha256(sha), bookId)

        val rawSession = "session-harbor-1"
        val previewSession = previewViewportKey(rawSession)
        val previewViewport = PdfViewport(
            page = 42,
            zoom = 2.5f,
            crop = 10,
            x = 0.25f,
            y = 0.6f,
            paged = true,
            night = true,
            following = false
        )
        viewportPrefs.edit().putString(previewSession, previewViewport.encode()).apply()
        seedRecentPreview(rawSession, page = 42)
        val (sel24, record24) = speechRecordFor(previewSession, pageNumber = 24, pageCount = 50, repeatedPage, sentenceSid = 3)
        speechStore.save(record24)

        val result = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = previewSession,
                previewPage = 42,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 50 },
                extractSelection = { _, page ->
                    assertEquals(24, page)
                    sel24
                }
            )
        )

        val applied = result as? PdfBookHandoffResult.Applied
            ?: throw AssertionError("expected Applied, got $result")
        assertEquals(bookId, applied.bookId)
        assertTrue(applied.clearedRecent)

        // Viewport carried independently to book key and reopens on page 42 even with audioPage=24.
        val bookKey = "book:$bookId:$sha"
        val writtenViewport = applied.viewport as? ViewportHandoffResult.Written
            ?: throw AssertionError("expected Written viewport, got ${applied.viewport}")
        assertEquals(bookKey, writtenViewport.key)
        assertEquals(previewViewport, writtenViewport.viewport)
        assertEquals(
            previewViewport,
            PdfViewport.restore(viewportPrefs.getString(bookKey, null), previewPage = null, audioPage = 24)
        )

        // Speech carried independently to chapter index 1 (pages 21..40), exact 3rd occurrence sid.
        val writtenSpeech = applied.speech as? SpeechHandoffResult.Written
            ?: throw AssertionError("expected Written speech, got ${applied.speech}")
        assertEquals(1, writtenSpeech.chapterIndex)
        assertEquals(0L, writtenSpeech.positionMs)
        assertEquals(3, writtenSpeech.sentenceSid)
        assertEquals(24, writtenSpeech.page)
        val storedProgress = requireNotNull(progress.load(bookId).getOrNull())
        assertEquals(1, storedProgress.chapterIndex)
        assertEquals(0L, storedProgress.positionMs)
        assertEquals(3, storedProgress.sentenceSid)

        // Recent preview keys cleared while ownedGrants preserved for PickedDocument.clearStale().
        assertNull(recentPrefs.getString("id", null))
        assertNull(recentPrefs.getString("name", null))
        assertNull(recentPrefs.getString("uri", null))
        assertEquals(setOf("content://doc/1"), recentPrefs.getStringSet("ownedGrants", null))
    }

    @Test
    fun followingViewport_preservedWhenSpeechAlignsToSamePage_andDetachedOnLatePageWithoutSpeech() = runBlocking {
        val (sourceFile, sha) = writePdfSource("follow.pdf", "follow-v1")
        val page24Text = "First on twenty four. Second on twenty four."
        val imported = importDevicePdf(
            sourceFile,
            mapOf(1 to "Intro.", 24 to page24Text, 42 to "Late page."),
            pageCount = 50
        )
        val bookId = imported.report.bookId
        val bundleDir = imported.report.bundleDir
        val bookKey = "book:$bookId:$sha"

        // Case 1: following=true on page 24 with speech aligned to page 24 keeps following=true.
        val sessionA = "preview:follow-a"
        val followingAt24 = PdfViewport(page = 24, zoom = 1.5f, following = true)
        viewportPrefs.edit().putString(sessionA, followingAt24.encode()).apply()
        val (sel24, rec24) = speechRecordFor(sessionA, 24, 50, page24Text, sentenceSid = 2)
        speechStore.save(rec24)

        val resA = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionA,
                previewPage = 24,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 50 },
                extractSelection = { _, _ -> sel24 }
            )
        ) as PdfBookHandoffResult.Applied
        assertEquals(true, (resA.viewport as ViewportHandoffResult.Written).viewport.following)

        // Case 2: durable recent page 42 with no saved viewport and no speech detaches follow so
        // reopening does not snap back to page 1.
        viewportPrefs.edit().clear().apply()
        speechStore.clear()
        val rawB = "follow-b"
        seedRecentPreview(rawB, page = 42)
        val resB = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = previewViewportKey(rawB),
                previewPage = null,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 50 }
            )
        ) as PdfBookHandoffResult.Applied
        val writtenB = resB.viewport as ViewportHandoffResult.Written
        assertEquals(42, writtenB.viewport.page)
        assertFalse(writtenB.viewport.following)
        assertEquals(42, PdfViewport.restore(viewportPrefs.getString(bookKey, null), null, audioPage = 1).page)
    }

    @Test
    fun verifiedDuplicateRenderedChapter_mapsSentenceToTimedStartMs() = runBlocking {
        val (sourceFile, sha) = writePdfSource("rendered.pdf", "rendered-v1")
        val bookId = DeviceBookIds.idForSha256(sha)
        val bundleDir = File(booksRoot, bookId).apply { mkdirs() }
        val page1Text = "Alpha sentence. Beta sentence."
        writeManualBundle(
            dir = bundleDir,
            specVersion = "2.0",
            renderState = "complete",
            bookId = bookId,
            sha = sha,
            sourceFile = sourceFile,
            renderedAudio = true,
            chapterJson = """
                {
                  "spec_version": "2.0",
                  "chapter": 1,
                  "title": "Pages 1-1",
                  "duration_ms": 5000,
                  "blocks": [
                    {
                      "id": 1,
                      "type": "para",
                      "sentences": [
                        { "sid": 1, "speaker": "narrator", "start_ms": 0, "end_ms": 2100, "text": "Alpha sentence. ", "page": 1 },
                        { "sid": 2, "speaker": "narrator", "start_ms": 2100, "end_ms": 5000, "text": "Beta sentence.", "page": 1 }
                      ]
                    }
                  ],
                  "pages": [ { "page": 1, "start_ms": 0 } ]
                }
            """.trimIndent()
        )
        val manifest = BundleParser.parseFrom(storage, "${bundleDir.absolutePath}/manifest.json").getOrThrow()
        library.importBundle(bundleDir.absolutePath, manifest).getOrThrow()

        val sessionId = "preview:rendered-dup"
        val (sel, rec) = speechRecordFor(sessionId, pageNumber = 1, pageCount = 1, page1Text, sentenceSid = 2)
        speechStore.save(rec)
        viewportPrefs.edit().putString(sessionId, PdfViewport(page = 1, zoom = 2f, following = true).encode()).apply()

        val result = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir.absolutePath,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                isDuplicate = true,
                readPageCount = { 1 },
                extractSelection = { _, _ -> sel }
            )
        ) as PdfBookHandoffResult.Applied

        val speech = result.speech as SpeechHandoffResult.Written
        assertEquals(0, speech.chapterIndex)
        assertEquals(2100L, speech.positionMs)
        assertNull(speech.sentenceSid)
        val saved = requireNotNull(progress.load(bookId).getOrNull())
        assertEquals(0, saved.chapterIndex)
        assertEquals(2100L, saved.positionMs)
        assertNull(saved.sentenceSid)
    }

    @Test
    fun duplicate_neverOverridesNewerProgressOrPreExistingBookViewport_butAllowsStrictlyNewerLiveSpeech() = runBlocking {
        val (sourceFile, sha) = writePdfSource("dup.pdf", "dup-v1")
        val page1Text = "Page one line."
        val page24Text = "Twenty four first. Twenty four second."
        val imported = importDevicePdf(sourceFile, mapOf(1 to page1Text, 24 to page24Text), pageCount = 30)
        val bookId = imported.report.bookId
        val bundleDir = imported.report.bundleDir
        val bookKey = "book:$bookId:$sha"

        // Existing book already has saved viewport at page 18 and saved progress at updatedAt=20_000.
        val existingViewport = PdfViewport(page = 18, zoom = 3f, following = false)
        viewportPrefs.edit().putString(bookKey, existingViewport.encode()).apply()
        nowMs = 20_000L
        progress.save(bookId, chapterIndex = 0, positionMs = 0L, sentenceSid = 1).getOrThrow()

        val sessionId = "preview:dup-session"
        viewportPrefs.edit().putString(sessionId, PdfViewport(page = 1, following = false).encode()).apply()
        val (sel24, rec24) = speechRecordFor(sessionId, 24, 30, page24Text, sentenceSid = 2)
        speechStore.save(rec24)

        // 1. Durable preview speech (unknown age -> speechUpdatedAtMs = null) never overrides existing progress or viewport.
        val durableRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                speechUpdatedAtMs = null,
                isDuplicate = true,
                readPageCount = { 30 },
                extractSelection = { _, _ -> sel24 }
            )
        ) as PdfBookHandoffResult.Applied
        assertEquals(ViewportHandoffResult.PreservedExisting, durableRes.viewport)
        assertEquals(SpeechHandoffResult.PreservedNewerOrExisting, durableRes.speech)
        assertEquals(existingViewport.encode(), viewportPrefs.getString(bookKey, null))
        assertEquals(0, progress.load(bookId).getOrNull()?.chapterIndex)

        // 2. Older live speech timestamp (19_000 <= 20_000) never overrides existing progress.
        val olderRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                speechUpdatedAtMs = 19_000L,
                isDuplicate = true,
                readPageCount = { 30 },
                extractSelection = { _, _ -> sel24 }
            )
        ) as PdfBookHandoffResult.Applied
        assertEquals(SpeechHandoffResult.PreservedNewerOrExisting, olderRes.speech)
        assertEquals(0, progress.load(bookId).getOrNull()?.chapterIndex)

        // 3. Strictly newer live speech timestamp (25_000 > 20_000) advances progress while still preserving existing viewport.
        nowMs = 25_000L
        val newerRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                speechUpdatedAtMs = 25_000L,
                isDuplicate = true,
                readPageCount = { 30 },
                extractSelection = { _, _ -> sel24 }
            )
        ) as PdfBookHandoffResult.Applied
        assertEquals(ViewportHandoffResult.PreservedExisting, newerRes.viewport)
        val writtenSpeech = newerRes.speech as SpeechHandoffResult.Written
        assertEquals(1, writtenSpeech.chapterIndex)
        assertEquals(2, writtenSpeech.sentenceSid)
        assertEquals(existingViewport.encode(), viewportPrefs.getString(bookKey, null))
        assertEquals(1, progress.load(bookId).getOrNull()?.chapterIndex)
        assertEquals(2, progress.load(bookId).getOrNull()?.sentenceSid)
    }

    @Test
    fun rejectsScribePcBundleRangeBundleSourceMismatchImportingMarkerAndMissingLibraryRow() = runBlocking {
        val (sourceFile, sha) = writePdfSource("same-title.pdf", "exact-pdf-bytes")
        val page1 = "Single page text."
        val sessionRaw = "session-strict"
        val sessionId = previewViewportKey(sessionRaw)
        viewportPrefs.edit().putString(sessionId, PdfViewport(page = 1, zoom = 2f, following = false).encode()).apply()
        seedRecentPreview(sessionRaw, page = 1)
        val (sel1, rec1) = speechRecordFor(sessionId, 1, 1, page1, sentenceSid = 1)
        speechStore.save(rec1)

        // 1. Scribe PC PDF bundle (spec 1.1, auloud:book:<sha> id, same bytes & title) -> REJECTED.
        val scribeId = DeviceBookIds.uuid5(DeviceBookIds.NAMESPACE_URL, "auloud:book:$sha").toString()
        val scribeDir = File(booksRoot, scribeId).apply { mkdirs() }
        writeManualBundle(
            dir = scribeDir,
            specVersion = "1.1",
            renderState = null,
            bookId = scribeId,
            sha = sha,
            sourceFile = sourceFile,
            renderedAudio = true,
            chapterJson = """
                {
                  "spec_version": "1.1",
                  "chapter": 1,
                  "title": "Pages 1-1",
                  "duration_ms": 5000,
                  "blocks": [
                    { "id": 1, "type": "para", "sentences": [
                      { "sid": 1, "speaker": "narrator", "start_ms": 0, "end_ms": 5000, "text": "$page1", "page": 1 }
                    ] }
                  ],
                  "pages": [ { "page": 1, "start_ms": 0 } ]
                }
            """.trimIndent()
        )
        library.importBundle(
            scribeDir.absolutePath,
            BundleParser.parseFrom(storage, "${scribeDir.absolutePath}/manifest.json").getOrThrow()
        ).getOrThrow()

        val scribeResult = handoff().handoff(
            PdfHandoffRequest(
                bookId = scribeId,
                bundleDir = scribeDir.absolutePath,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                isDuplicate = true,
                readPageCount = { 1 },
                extractSelection = { _, _ -> sel1 }
            )
        )
        assertTrue("Scribe bundle must be rejected: $scribeResult", scribeResult is PdfBookHandoffResult.Rejected)
        assertNull(viewportPrefs.getString("book:$scribeId:$sha", null))
        assertNull(progress.load(scribeId).getOrNull())
        assertEquals(sessionRaw, recentPrefs.getString("id", null))

        // 2. Range device bundle (range id + source_index) -> REJECTED.
        val rangeId = DeviceBookIds.uuid5(DeviceBookIds.NAMESPACE_URL, "auloud:device-book:$sha:chapters:1").toString()
        val rangeDir = File(booksRoot, rangeId).apply { mkdirs() }
        writeManualBundle(
            dir = rangeDir,
            specVersion = "2.0",
            renderState = "none",
            bookId = rangeId,
            sha = sha,
            sourceFile = sourceFile,
            renderedAudio = false,
            sourceIndex = 1,
            chapterJson = """
                {
                  "spec_version": "2.0",
                  "chapter": 1,
                  "source_index": 1,
                  "title": "Pages 1-1",
                  "blocks": [
                    { "id": 1, "type": "para", "sentences": [
                      { "sid": 1, "speaker": "narrator", "text": "$page1", "page": 1 }
                    ] }
                  ]
                }
            """.trimIndent()
        )
        library.importBundle(
            rangeDir.absolutePath,
            BundleParser.parseFrom(storage, "${rangeDir.absolutePath}/manifest.json").getOrThrow()
        ).getOrThrow()

        val rangeResult = handoff().handoff(
            PdfHandoffRequest(
                bookId = rangeId,
                bundleDir = rangeDir.absolutePath,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                isDuplicate = true
            )
        )
        assertTrue("Range bundle must be rejected: $rangeResult", rangeResult is PdfBookHandoffResult.Rejected)

        // 3. Valid full device book, then test source byte mismatch, .importing marker, and missing library row.
        val imported = importDevicePdf(sourceFile, mapOf(1 to page1), pageCount = 1)
        val deviceId = imported.report.bookId
        val deviceDir = imported.report.bundleDir

        // 3a. Different source bytes (even same title/length).
        val (otherFile, _) = writePdfSource("same-title-other.pdf", "exact-pdf-byteX")
        val mismatchRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = deviceId,
                bundleDir = deviceDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { otherFile.inputStream() }
            )
        )
        assertTrue("Byte mismatch must be rejected: $mismatchRes", mismatchRes is PdfBookHandoffResult.Rejected)

        // 3b. Active .importing marker.
        val marker = File(deviceDir, IngestPipeline.IMPORTING_FILENAME).apply { writeText(deviceId) }
        val importingRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = deviceId,
                bundleDir = deviceDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() }
            )
        )
        assertTrue("Importing bundle must be rejected: $importingRes", importingRes is PdfBookHandoffResult.Rejected)
        assertTrue(marker.delete())

        // 3c. Book marked missing in LibraryRepository.
        library.refreshMissing(emptyList()).getOrThrow()
        val missingRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = deviceId,
                bundleDir = deviceDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() }
            )
        )
        assertTrue("Missing book must be rejected: $missingRes", missingRes is PdfBookHandoffResult.Rejected)
        assertNull(viewportPrefs.getString("book:$deviceId:$sha", null))
        assertNull(progress.load(deviceId).getOrNull())
    }

    @Test
    fun dialogueSplitSentenceAndWhitespaceParagraphDifferenceAlignUniquely_whileAmbiguousOrMismatchedRejectSpeech() = runBlocking {
        val (sourceFile, _) = writePdfSource("dialogue.pdf", "dialogue-v1")
        val page1Text = "Opening line.\n\nHe said, \"Go now.\" Closing line."
        val imported = importDevicePdf(sourceFile, mapOf(1 to page1Text), pageCount = 1)
        val bookId = imported.report.bookId
        val bundleDir = imported.report.bundleDir

        // 1. Direct chapter-reconstructed alignment (no extractSelection) aligns dialogue-split sentence uniquely.
        val sessionA = "preview:dialogue-a"
        val (_, dialogueRec) = speechRecordFor(sessionA, pageNumber = 1, pageCount = 1, page1Text, sentenceSid = 2)
        speechStore.save(dialogueRec)

        val directRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionA,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 1 },
                extractSelection = null
            )
        ) as PdfBookHandoffResult.Applied
        val written = directRes.speech as SpeechHandoffResult.Written
        assertEquals(0, written.chapterIndex)
        // sid 1 = "Opening line.", sid 2 = "He said, " (start of dialogue-split sentence), sid 3 = "\"Go now.\" ", sid 4 = "Closing line."
        assertEquals(2, written.sentenceSid)

        // 2. Selection-assisted alignment succeeds when paragraph whitespace differs ("\n\n" vs " ") but whole-page text & sentenceHash match.
        progress.delete(bookId).getOrThrow()
        val singleSpacePage = "Opening line. He said, \"Go now.\" Closing line."
        val sessionB = "preview:dialogue-b"
        val (selSingle, recSingle) = speechRecordFor(sessionB, pageNumber = 1, pageCount = 1, singleSpacePage, sentenceSid = 3)
        speechStore.save(recSingle)

        val wsRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionB,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 1 },
                extractSelection = { _, _ -> selSingle }
            )
        ) as PdfBookHandoffResult.Applied
        val writtenWs = wsRes.speech as SpeechHandoffResult.Written
        assertEquals(4, writtenWs.sentenceSid)

        // 3. Uncertain reading order rejects speech alignment while still carrying viewport.
        progress.delete(bookId).getOrThrow()
        viewportPrefs.edit().clear().apply()
        val sessionC = "preview:dialogue-c"
        viewportPrefs.edit().putString(sessionC, PdfViewport(page = 1, zoom = 2f, following = false).encode()).apply()
        speechStore.save(dialogueRec.copy(sessionId = sessionC))
        val uncertainSel = PdfSelection(buildList {
            addAll(lineGlyphs("Left column.", left = 0.05f, top = 0.10f, trailingNewline = true))
            addAll(lineGlyphs("Right column.", left = 0.55f, top = 0.10f, trailingNewline = false))
        })
        assertTrue(uncertainSel.uncertain)
        val uncertainRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionC,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 1 },
                extractSelection = { _, _ -> uncertainSel }
            )
        ) as PdfBookHandoffResult.Applied
        assertTrue(uncertainRes.speech is SpeechHandoffResult.Unaligned)
        assertTrue(uncertainRes.viewport is ViewportHandoffResult.Written)
        assertNull(progress.load(bookId).getOrNull())

        // 4. Page count mismatch rejects speech alignment.
        val countMismatchRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionC,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 2 },
                extractSelection = null
            )
        ) as PdfBookHandoffResult.Applied
        assertTrue(countMismatchRes.speech is SpeechHandoffResult.Unaligned)
        assertNull(progress.load(bookId).getOrNull())

        // 5. Speech record from a different session is ignored.
        val otherSessionRes = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = "preview:different-session",
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 1 }
            )
        ) as PdfBookHandoffResult.Applied
        assertEquals(SpeechHandoffResult.NoPreviewSpeech, otherSessionRes.speech)
    }

    @Test
    fun importViewModelFlow_handsOffOnImportAndDismiss_tracksLiveSpeechWithoutStoppingIt() = runBlocking {
        val (sourceFile, sha) = writePdfSource("live.pdf", "live-pdf-bytes")
        val page1Text = "First sentence. Second sentence."
        val page2Text = "Page two first. Page two second."
        val pages = mapOf(1 to page1Text, 2 to page2Text)
        val rawSession = "live-session-1"
        val previewSession = previewViewportKey(rawSession)

        val sel1 = selectionForText(page1Text)
        val sel2 = selectionForText(page2Text)
        val speechPage1 = checkNotNull(PdfSpeechPage.from(sel1))
        val speechPage2 = checkNotNull(PdfSpeechPage.from(sel2))

        // Attach real store to PdfSpeechBridge and start an active preview speech request.
        PdfSpeechBridge.attachStore(speechStore)
        val request = PdfSpeechRequest(previewSession, 1, 2, 2, speechPage1) { num ->
            if (num == 2) speechPage2 else null
        }
        activeBridgeRequest = request
        val token = PdfSpeechBridge.offer(request)
        assertNotNull(PdfSpeechBridge.take(token))

        val handoffJobs = Channel<Job>(Channel.UNLIMITED)
        val handoffImpl = handoff()
        val vm = ImportViewModel(
            runImport = { file, name, onProgress ->
                IngestPipeline.importPdf(
                    pdfFile = file,
                    booksRoot = booksRoot.absolutePath,
                    storage = storage,
                    library = library,
                    clock = { nowMs },
                    ioDispatcher = Dispatchers.Unconfined,
                    onProgress = onProgress,
                    onPrepareProgress = onProgress,
                    displayName = name,
                    openBook = { MapPdfBook(pages, 2, "Live Book") }
                )
            },
            ioDispatcher = Dispatchers.Unconfined,
            externalScope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs },
            onPdfHandoff = { event ->
                handoffJobs.send(currentCoroutineContext().job)
                handoffImpl.handoff(
                    PdfHandoffRequest(
                        bookId = event.bookId,
                        bundleDir = event.bundleDir,
                        previewSessionId = event.previewSessionId,
                        previewPage = event.previewPage,
                        openPreviewSource = { event.sourceFile.inputStream() },
                        speechUpdatedAtMs = event.speechUpdatedAtMs,
                        isDuplicate = event.isDuplicate,
                        clearRecentOnSuccess = true,
                        clearPreviewSessionOnSuccess = false,
                        readPageCount = { 2 },
                        extractSelection = { _, page -> if (page == 1) sel1 else sel2 }
                    ),
                    sessionState = event.sessionState
                )
            }
        )

        var previewRef: PdfPreview? = null
        val pick: PickDocument = { _, show ->
            val preview = PdfPreview(
                source = OriginalPdfSource(storage, sourceFile.absolutePath, viewportId = previewSession),
                initialPage = 1,
                privateCopy = sourceFile
            ) { shown ->
                seedRecentPreview(rawSession, shown)
            }
            previewRef = preview
            show(preview)
            sourceFile
        }

        // Start pick; preview opens before import runs.
        assertTrue(vm.startPicked("live.pdf", pick))
        val preview = requireNotNull(previewRef)

        // Live speech speaks page 1 sentence 2 while viewport sits on page 1.
        nowMs = 11_000L
        PdfSpeechBridge.publish(request, 1, 2, speechPage1.text)
        viewportPrefs.edit().putString(previewSession, PdfViewport(page = 1, zoom = 1.5f, following = true).encode()).apply()

        // First frame completes import -> first handoff runs immediately before Succeeded.
        nowMs = 12_000L
        preview.shown(1)
        withTimeout(10_000) { handoffJobs.receive().join() }
        val succeeded = vm.state.value as? ImportUiState.Succeeded
            ?: throw AssertionError("expected Succeeded, got ${vm.state.value}")
        val bookId = succeeded.report.bookId
        val bookKey = "book:$bookId:$sha"

        assertEquals(2, progress.load(bookId).getOrNull()?.sentenceSid)
        assertEquals(1, PdfViewport.restore(viewportPrefs.getString(bookKey, null), null, null).page)
        assertNull(recentPrefs.getString("id", null))
        // Live speech MUST NOT be stopped!
        assertNotNull(PdfSpeechBridge.state.value)
        assertEquals(previewSession, PdfSpeechBridge.state.value?.id)

        // While still on the result screen, user flips to page 2 and live speech advances to page 2 sentence 2.
        nowMs = 15_000L
        request.load(2)
        PdfSpeechBridge.publish(request, 2, 2, speechPage2.text)
        preview.shown(2)
        // Close immediately, while the debounced preferences still contain page 1.
        preview.handoffState.lastDrawn = PdfViewport(page = 2, zoom = 2f, following = false)

        // Dismiss runs final handoff updating both viewport (same session wrote it) and newer speech progress.
        vm.reset()
        withTimeout(10_000) { handoffJobs.receive().join() }
        assertEquals(ImportUiState.Idle, vm.state.value)
        val finalViewport = parseSavedPdfViewport(viewportPrefs.getString(bookKey, null))
        assertEquals(PdfViewport(page = 2, zoom = 2f, following = false), finalViewport)
        // Chapter 0 has page 1 (sids 1, 2) + page 2 (sids 3, 4) -> page 2 sentence 2 is sid 4.
        assertEquals(4, progress.load(bookId).getOrNull()?.sentenceSid)
        assertNull(recentPrefs.getString("id", null))
        // Live speech is STILL running uninterrupted after dismiss!
        assertEquals(previewSession, PdfSpeechBridge.state.value?.id)
        assertEquals(2, PdfSpeechBridge.state.value?.speaking?.page)

        // A later audible seek after closing the preview is transferred when speech stops.
        nowMs = 20_000L
        PdfSpeechBridge.publish(request, 2, 1, speechPage2.text)
        PdfSpeechBridge.clear(request)
        withTimeout(10_000) { handoffJobs.receive().join() }
        assertEquals(3, progress.load(bookId).getOrNull()?.sentenceSid)
        assertEquals(finalViewport, parseSavedPdfViewport(viewportPrefs.getString(bookKey, null)))
        vm.onCleared()
    }

    @Test
    fun cancelledPreviewReleasesItsSpeechObserverWithoutDismissal() = runBlocking {
        val (file, _) = writePdfSource("cancel.pdf", "staged")
        withTimeout(5_000) {
            kotlinx.coroutines.coroutineScope {
                val model = ImportViewModel(
                    runImport = { _, _, _ -> kotlinx.coroutines.awaitCancellation() },
                    ioDispatcher = Dispatchers.Unconfined,
                    externalScope = this
                )
                val preview = PdfPreview(
                    OriginalPdfSource(storage, file.absolutePath, "preview:cancel"), 1, file
                ) {}
                assertTrue(model.startPicked("cancel.pdf") { _, show -> show(preview); file })
                preview.shown(1)
                model.cancel()
                assertEquals(ImportUiState.Cancelled, model.state.value)
            }
        }
    }

    @Test
    fun importViewModelFlow_failedAndCancelledNeverHandoffOrClearDurableRecent() {
        val (sourceFile, _) = writePdfSource("fail.pdf", "fail-bytes")
        val rawSession = "fail-session"
        val previewSession = previewViewportKey(rawSession)
        seedRecentPreview(rawSession, page = 7)

        var handoffCalls = 0
        val vm = ImportViewModel(
            runImport = { _, _, _ -> IngestOutcome.Failed(listOf("fail.pdf: no readable chapters")) },
            ioDispatcher = Dispatchers.Unconfined,
            externalScope = CoroutineScope(Dispatchers.Unconfined),
            onPdfHandoff = { handoffCalls++ }
        )

        var previewRef: PdfPreview? = null
        assertTrue(vm.startPicked("fail.pdf") { _, show ->
            val preview = PdfPreview(
                OriginalPdfSource(storage, sourceFile.absolutePath, viewportId = previewSession),
                initialPage = 7,
                privateCopy = sourceFile
            ) { seedRecentPreview(rawSession, it) }
            previewRef = preview
            show(preview)
            sourceFile
        })
        requireNotNull(previewRef).shown(7)
        assertTrue(vm.state.value is ImportUiState.Failed)
        vm.reset()

        assertEquals(0, handoffCalls)
        assertEquals(rawSession, recentPrefs.getString("id", null))
        vm.onCleared()
    }

    @Test
    fun importViewModelFlow_duplicateTriggersHandoffOnOutcomeAndDismiss_andOptionalNullProgressStillHandsOffViewport() = runBlocking {
        val (sourceFile, sha) = writePdfSource("dup-vm.pdf", "dup-vm-bytes")
        val page1Text = "Duplicate first. Duplicate second."
        val imported = importDevicePdf(sourceFile, mapOf(1 to page1Text), pageCount = 1)
        val bookId = imported.report.bookId
        val bundleDir = imported.report.bundleDir
        val bookKey = "book:$bookId:$sha"

        val rawSession = "dup-vm-session"
        val previewSession = previewViewportKey(rawSession)
        val (sel1, rec1) = speechRecordFor(previewSession, pageNumber = 1, pageCount = 1, page1Text, sentenceSid = 2)
        speechStore.save(rec1)
        viewportPrefs.edit().putString(previewSession, PdfViewport(page = 1, zoom = 2f, following = false).encode()).apply()
        seedRecentPreview(rawSession, page = 1)

        // With progress == null, viewport still hands off and speech reports ProgressUnavailable cleanly.
        val noProgressRes = handoff(progressRepo = null).handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = previewSession,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                isDuplicate = true,
                clearRecentOnSuccess = false,
                readPageCount = { 1 },
                extractSelection = { _, _ -> sel1 }
            )
        ) as PdfBookHandoffResult.Applied
        assertEquals(SpeechHandoffResult.ProgressUnavailable, noProgressRes.speech)
        assertTrue(noProgressRes.viewport is ViewportHandoffResult.Written)
        viewportPrefs.edit().remove(bookKey).apply()

        // Duplicate outcome through ImportViewModel runs handoff on completion and on dismiss.
        val events = ArrayList<PdfImportHandoffEvent>()
        val handoffJobs = Channel<Job>(Channel.UNLIMITED)
        val handoffImpl = handoff()
        val vm = ImportViewModel(
            runImport = { _, _, _ -> IngestOutcome.Duplicate(bookId, bundleDir) },
            ioDispatcher = Dispatchers.Unconfined,
            externalScope = CoroutineScope(Dispatchers.Unconfined),
            clock = { nowMs },
            onPdfHandoff = { event ->
                handoffJobs.send(currentCoroutineContext().job)
                events.add(event)
                handoffImpl.handoff(
                    PdfHandoffRequest(
                        bookId = event.bookId,
                        bundleDir = event.bundleDir,
                        previewSessionId = event.previewSessionId,
                        previewPage = event.previewPage,
                        openPreviewSource = { event.sourceFile.inputStream() },
                        speechUpdatedAtMs = event.speechUpdatedAtMs,
                        isDuplicate = event.isDuplicate,
                        clearRecentOnSuccess = true,
                        clearPreviewSessionOnSuccess = event.isDismiss,
                        readPageCount = { 1 },
                        extractSelection = { _, _ -> sel1 }
                    ),
                    sessionState = event.sessionState
                )
            }
        )

        var previewRef: PdfPreview? = null
        assertTrue(vm.startPicked("dup-vm.pdf") { _, show ->
            val preview = PdfPreview(
                OriginalPdfSource(storage, sourceFile.absolutePath, viewportId = previewSession),
                initialPage = 1,
                privateCopy = sourceFile
            ) { seedRecentPreview(rawSession, it) }
            previewRef = preview
            show(preview)
            sourceFile
        })
        requireNotNull(previewRef).shown(1)
        withTimeout(10_000) { handoffJobs.receive().join() }
        assertTrue(vm.state.value is ImportUiState.AlreadyInLibrary)
        assertEquals(1, events.size)
        assertTrue(events[0].isDuplicate)
        assertFalse(events[0].isDismiss)
        assertEquals(2, progress.load(bookId).getOrNull()?.sentenceSid)
        assertEquals(rawSession, vm.verifiedPendingSessionRawId())

        vm.reset()
        withTimeout(10_000) { handoffJobs.receive().join() }
        assertEquals(2, events.size)
        assertTrue(events[1].isDismiss)
        assertNull(recentPrefs.getString("id", null))
        assertNull(speechStore.loadFor(previewSession))
        vm.onCleared()
    }

    @Test
    fun concurrentProgressUpdateDuringAlignment_isNeverOverridden() = runBlocking {
        val (sourceFile, _) = writePdfSource("race.pdf", "race-bytes")
        val page1Text = "Race one. Race two."
        val imported = importDevicePdf(sourceFile, mapOf(1 to page1Text), pageCount = 1)
        val bookId = imported.report.bookId
        val bundleDir = imported.report.bundleDir

        val sessionId = "preview:race-session"
        val (sel1, rec1) = speechRecordFor(sessionId, pageNumber = 1, pageCount = 1, page1Text, sentenceSid = 1)
        speechStore.save(rec1)

        val result = handoff().handoff(
            PdfHandoffRequest(
                bookId = bookId,
                bundleDir = bundleDir,
                previewSessionId = sessionId,
                previewPage = 1,
                openPreviewSource = { sourceFile.inputStream() },
                readPageCount = { 1 },
                extractSelection = { _, _ ->
                    // Simulate book playback saving progress while slow page alignment runs.
                    nowMs = 50_000L
                    progress.save(bookId, chapterIndex = 0, positionMs = 0L, sentenceSid = 2).getOrThrow()
                    sel1
                }
            )
        ) as PdfBookHandoffResult.Applied

        assertEquals(SpeechHandoffResult.PreservedNewerOrExisting, result.speech)
        assertEquals(2, progress.load(bookId).getOrNull()?.sentenceSid)
    }

    private fun writeManualBundle(
        dir: File,
        specVersion: String,
        renderState: String?,
        bookId: String,
        sha: String,
        sourceFile: File,
        renderedAudio: Boolean,
        sourceIndex: Int? = null,
        chapterJson: String
    ) {
        val sourceDir = File(dir, "source").apply { mkdirs() }
        sourceFile.copyTo(File(sourceDir, "book.pdf"), overwrite = true)
        val textDir = File(dir, "text").apply { mkdirs() }
        File(textDir, "ch001.json").writeText(chapterJson, Charsets.UTF_8)
        if (renderedAudio) {
            val audioDir = File(dir, "audio").apply { mkdirs() }
            File(audioDir, "ch001.mp3").writeBytes(byteArrayOf(0x49, 0x44, 0x33))
        }
        val renderStateLine = if (renderState != null) """  "render_state": "$renderState",""" else ""
        val audioObj = if (renderedAudio) {
            """  "audio": { "format": "mp3", "channels": 1, "sample_rate": 24000, "bitrate_kbps": 64, "cbr": true },"""
        } else {
            ""
        }
        val chapterAudioFields = if (renderedAudio) {
            """, "audio": "audio/ch001.mp3", "duration_ms": 5000"""
        } else {
            ""
        }
        val sourceIndexField = if (sourceIndex != null) """, "source_index": $sourceIndex""" else ""
        val manifestJson = """
            {
              "spec_version": "$specVersion",
              $renderStateLine
              "id": "$bookId",
              "title": "Harbor Manual",
              "type": "pdf",
              "source": { "file": "source/book.pdf", "sha256": "$sha" },
              $audioObj
              "voices": {
                "narrator": { "engine": "system", "voice": "default", "speed": 1.0, "pitch": 1.0 },
                "dialogue": { "engine": "system", "voice": "default", "speed": 1.0, "pitch": 1.0 }
              },
              "chapters": [
                { "index": 1, "title": "Pages 1-1", "text": "text/ch001.json"$chapterAudioFields$sourceIndexField }
              ]
            }
        """.trimIndent()
        File(dir, IngestWriter.MANIFEST_REL).writeText(manifestJson, Charsets.UTF_8)
    }

    private fun bytesSha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class MapPdfBook(
        private val pages: Map<Int, String>,
        override val pageCount: Int,
        override val title: String?,
        override val author: String? = null
    ) : PdfBook {
        override fun pageText(page: Int): String = pages[page] ?: ""
        override fun close() = Unit
    }

    private class FakeLibraryRepository(
        private val clock: () -> Long
    ) : LibraryRepository {
        private val rows = LinkedHashMap<String, BookEntity>()
        private val flow = MutableStateFlow<List<BookEntity>>(emptyList())

        override fun books(): Flow<List<BookEntity>> = flow

        override suspend fun book(bookId: String): BookEntity? = rows[bookId]

        override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
            val existing = rows[manifest.id]
            val entity = BookEntity(
                id = manifest.id,
                title = manifest.title,
                author = manifest.author,
                bundlePath = bundleDir,
                coverPath = null,
                durationMs = manifest.chapters.sumOf { it.durationMs ?: 0L },
                addedAt = existing?.addedAt ?: clock(),
                isMissing = false
            )
            rows[manifest.id] = entity
            flow.value = rows.values.toList()
            return Result.success(entity)
        }

        override suspend fun refreshMissing(presentBundleDirs: Collection<String>): Result<Unit> {
            val present = presentBundleDirs.map { it.trimEnd('/') }.toSet()
            for ((id, book) in rows.entries.toList()) {
                rows[id] = book.copy(isMissing = book.bundlePath.trimEnd('/') !in present)
            }
            flow.value = rows.values.toList()
            return Result.success(Unit)
        }

        override suspend fun deleteBook(bookId: String): Result<Unit> {
            rows.remove(bookId)
            flow.value = rows.values.toList()
            return Result.success(Unit)
        }
    }

    private class FakeProgressRepository(
        private val clock: () -> Long
    ) : ProgressRepository {
        private val rows = LinkedHashMap<String, ProgressEntity>()
        private val flow = MutableStateFlow<Map<String, ProgressEntity>>(emptyMap())

        override suspend fun save(
            bookId: String,
            chapterIndex: Int,
            positionMs: Long,
            sentenceSid: Int?
        ): Result<Unit> {
            require(bookId.isNotBlank())
            require(chapterIndex >= 0)
            require(positionMs >= 0)
            require(sentenceSid == null || sentenceSid >= 1)
            rows[bookId] = ProgressEntity(bookId, chapterIndex, positionMs, clock(), sentenceSid)
            flow.value = rows.toMap()
            return Result.success(Unit)
        }

        override suspend fun load(bookId: String): Result<ProgressEntity?> =
            Result.success(rows[bookId])

        override fun observeAll(): Flow<Map<String, ProgressEntity>> = flow

        override suspend fun delete(bookId: String): Result<Unit> {
            rows.remove(bookId)
            flow.value = rows.toMap()
            return Result.success(Unit)
        }
    }
}
