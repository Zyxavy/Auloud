package app.auloud.player.library

import android.content.SharedPreferences
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.Manifest
import app.auloud.player.bundle.Sentence
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressEntity
import app.auloud.player.data.ProgressRepository
import app.auloud.player.ingest.DeviceBookIds
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.ingest.IngestWriter
import app.auloud.player.ingest.SentenceSplitter
import app.auloud.player.ingest.StructureCleaner
import app.auloud.player.playback.PdfSpeechPage
import app.auloud.player.playback.PdfSpeechResumeRecord
import app.auloud.player.playback.PdfSpeechResumeStore
import app.auloud.player.playback.sha256Hex
import app.auloud.player.reader.PdfSelection
import app.auloud.player.reader.PdfPaper
import app.auloud.player.reader.PdfViewport
import app.auloud.player.storage.BundleStorage
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PDF_VIEWPORTS_PREFS = "pdf-viewports"
internal const val RECENT_PDF_PREFS = "recent-pdf"
internal const val PREVIEW_VIEWPORT_PREFIX = "preview:"

/**
 * Per-import-session handoff memory shared between import completion and result-screen
 * dismiss so a dismiss pass can update a book viewport written by this same session
 * without ever overwriting a pre-existing book viewport from an earlier session.
 */
internal class PdfHandoffSessionState {
    // The result can close before the reader's debounced preferences write.
    @Volatile
    var lastDrawn: PdfViewport? = null

    @Volatile
    var lastWrittenBookViewport: String? = null

    @Volatile
    var verifiedApplied: Boolean = false
}

internal data class PdfHandoffRequest(
    val bookId: String,
    val bundleDir: String,
    val previewSessionId: String,
    val previewPage: Int? = null,
    val openPreviewSource: () -> InputStream?,
    /**
     * Epoch millis when live preview speech became audible in this session, or null when
     * the saved speech record came only from durable storage (unknown age). Existing book
     * progress is overwritten only when this timestamp is strictly newer than
     * [ProgressEntity.updatedAt].
     */
    val speechUpdatedAtMs: Long? = null,
    val isDuplicate: Boolean = false,
    val clearRecentOnSuccess: Boolean = true,
    val clearPreviewSessionOnSuccess: Boolean = false,
    val readPageCount: (suspend (bundleSourcePath: String) -> Int)? = null,
    val extractSelection: (suspend (bundleSourcePath: String, page: Int) -> PdfSelection?)? = null
)

internal sealed interface ViewportHandoffResult {
    data class Written(val key: String, val viewport: PdfViewport) : ViewportHandoffResult
    data object PreservedExisting : ViewportHandoffResult
    data object NoPreviewViewport : ViewportHandoffResult
}

internal sealed interface SpeechHandoffResult {
    data class Written(
        val chapterIndex: Int,
        val positionMs: Long,
        val sentenceSid: Int?,
        val page: Int
    ) : SpeechHandoffResult

    data object AlreadyAtPosition : SpeechHandoffResult
    data object PreservedNewerOrExisting : SpeechHandoffResult
    data object NoPreviewSpeech : SpeechHandoffResult
    data object ProgressUnavailable : SpeechHandoffResult
    data class Unaligned(val reason: String) : SpeechHandoffResult
}

internal sealed interface PdfBookHandoffResult {
    data class Applied(
        val bookId: String,
        val viewportId: String,
        val viewport: ViewportHandoffResult,
        val speech: SpeechHandoffResult,
        val clearedRecent: Boolean
    ) : PdfBookHandoffResult

    data class Rejected(val reason: String) : PdfBookHandoffResult
}

internal data class AlignedPdfSpeech(
    val chapterIndex: Int,
    val sid: Int,
    val startMs: Long?,
    val isRenderedChapter: Boolean,
    val page: Int
)

/**
 * WP26 (PDF7 #90): carries a private PDF preview session's viewport and last audible
 * speech position separately into the matching validated full device PDF book.
 *
 * Security and identity invariants:
 * - Never matches by title, display name, or URI.
 * - Requires a complete, validated spec 2.0 PDF device book (`manifest.id` equal to
 *   `DeviceBookIds.idForSha256(sha)`, no range `source_index`, no `.importing` marker,
 *   present and not missing in [LibraryRepository] at `bundleDir`).
 * - Verifies byte-for-byte equality and SHA-256 between the preview source stream and
 *   the bundle's `source/book.pdf` read through [BundleStorage].
 * - Binds preview viewport, durable recent preview, and preview speech strictly to the
 *   preview session ID (`preview:<rawSessionId>`).
 * - Aligns speech only on an exact, unique page + sentence match verified by saved
 *   `pageCount`, `pageHash`, `sentenceHash`, `sid`, and character offsets.
 * - Never overrides newer existing book progress or stops live speech.
 *
 * API 24 safe: pure Kotlin, `java.io.InputStream`, `java.security.MessageDigest`, and
 * Android `SharedPreferences` interface only.
 */
internal class PdfBookHandoff(
    private val storage: BundleStorage,
    private val library: LibraryRepository,
    private val progress: ProgressRepository?,
    private val viewportPrefs: SharedPreferences,
    private val recentPrefs: SharedPreferences,
    private val speechResumeStore: PdfSpeechResumeStore
) {

    suspend fun handoff(
        request: PdfHandoffRequest,
        sessionState: PdfHandoffSessionState = PdfHandoffSessionState()
    ): PdfBookHandoffResult {
        val rawSessionId = previewRawSessionId(request.previewSessionId)
            ?: return PdfBookHandoffResult.Rejected("invalid preview session id")

        val importingPath = BundleValidator.safeJoin(request.bundleDir, IngestPipeline.IMPORTING_FILENAME)
            ?: return PdfBookHandoffResult.Rejected("invalid bundle directory")
        if (safeStorageExists(importingPath)) {
            return PdfBookHandoffResult.Rejected("bundle import is still in progress")
        }

        val manifestPath = BundleValidator.safeJoin(request.bundleDir, IngestWriter.MANIFEST_REL)
            ?: return PdfBookHandoffResult.Rejected("invalid manifest path")
        val manifest = try {
            BundleParser.parseFrom(storage, manifestPath).getOrNull()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return PdfBookHandoffResult.Rejected("manifest unreadable or invalid")

        val source = manifest.source
        val sourceRel = source?.file
        val manifestSha = source?.sha256
        if (source == null || source.omitted == true || sourceRel.isNullOrBlank() || manifestSha.isNullOrBlank()) {
            return PdfBookHandoffResult.Rejected("bundle omits retained PDF source or sha256")
        }
        if (!isFullDevicePdfManifest(manifest, request.bookId, manifestSha)) {
            return PdfBookHandoffResult.Rejected("not a full device PDF book")
        }

        val bundleSourcePath = BundleValidator.safeJoin(request.bundleDir, sourceRel)
            ?: return PdfBookHandoffResult.Rejected("bundle source path escapes bundle")
        if (!safeStorageExists(bundleSourcePath)) {
            return PdfBookHandoffResult.Rejected("bundle source PDF missing")
        }

        val book = try {
            library.book(manifest.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (book == null || book.isMissing ||
            book.bundlePath.trimEnd('/') != request.bundleDir.trimEnd('/')
        ) {
            return PdfBookHandoffResult.Rejected("book missing or path mismatch in library")
        }

        val validationErrors = try {
            BundleValidator.validate(
                bundleDirPath = request.bundleDir,
                manifest = manifest,
                exists = storage::exists,
                readText = storage::readText,
                textSize = storage::sizeBytes,
                hashSource = false,
                openInput = storage::openInput
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            listOf("validation failed: ${e.message}")
        }
        if (validationErrors.isNotEmpty()) {
            return PdfBookHandoffResult.Rejected("bundle validation failed: ${validationErrors.first()}")
        }

        val bytesMatch = verifyPreviewAgainstBundleSource(
            openPreviewSource = request.openPreviewSource,
            bundleSourcePath = bundleSourcePath,
            expectedSha256 = manifestSha
        )
        if (!bytesMatch) {
            return PdfBookHandoffResult.Rejected("source bytes or hash mismatch")
        }

        val actualPageCount = readVerifiedPageCount(request.readPageCount, bundleSourcePath)

        val speechRecord = try {
            speechResumeStore.loadFor(request.previewSessionId)
        } catch (_: Exception) {
            null
        }
        val existingProgressResult = if (progress != null) {
            try {
                progress.load(manifest.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Result.failure(e)
            }
        } else {
            null
        }
        val existingProgress = existingProgressResult?.getOrNull()

        val speechResult = handoffSpeech(
            manifest = manifest,
            bundleDir = request.bundleDir,
            bundleSourcePath = bundleSourcePath,
            record = speechRecord,
            existingProgressResult = existingProgressResult,
            speechUpdatedAtMs = request.speechUpdatedAtMs,
            actualPageCount = actualPageCount,
            pageCountRequested = request.readPageCount != null,
            extractSelection = request.extractSelection
        )

        val alignedSpeechPage = when (speechResult) {
            is SpeechHandoffResult.Written -> speechResult.page
            SpeechHandoffResult.AlreadyAtPosition -> speechRecord?.page
            else -> null
        }

        val viewportResult = handoffViewport(
            manifest = manifest,
            previewSessionId = request.previewSessionId,
            rawSessionId = rawSessionId,
            previewPage = request.previewPage,
            actualPageCount = actualPageCount,
            alignedSpeechPage = alignedSpeechPage,
            hasOtherBookProgress = existingProgress != null && alignedSpeechPage == null,
            noPreviewSpeech = speechResult is SpeechHandoffResult.NoPreviewSpeech,
            sessionState = sessionState
        )

        val clearedRecent = if (request.clearRecentOnSuccess) {
            clearRecentPreviewIfSession(recentPrefs, rawSessionId)
        } else {
            false
        }

        if (request.clearPreviewSessionOnSuccess) {
            runCatching { speechResumeStore.clearIfSession(request.previewSessionId) }
            runCatching { viewportPrefs.edit().remove(request.previewSessionId).apply() }
        }

        sessionState.verifiedApplied = true
        return PdfBookHandoffResult.Applied(
            bookId = manifest.id,
            viewportId = requireNotNull(bookViewportKey(manifest)),
            viewport = viewportResult,
            speech = speechResult,
            clearedRecent = clearedRecent
        )
    }

    private suspend fun handoffSpeech(
        manifest: Manifest,
        bundleDir: String,
        bundleSourcePath: String,
        record: PdfSpeechResumeRecord?,
        existingProgressResult: Result<ProgressEntity?>?,
        speechUpdatedAtMs: Long?,
        actualPageCount: Int?,
        pageCountRequested: Boolean,
        extractSelection: (suspend (String, Int) -> PdfSelection?)?
    ): SpeechHandoffResult {
        if (record == null) return SpeechHandoffResult.NoPreviewSpeech
        val repo = progress ?: return SpeechHandoffResult.ProgressUnavailable
        val existingLoad = existingProgressResult ?: return SpeechHandoffResult.ProgressUnavailable
        if (existingLoad.isFailure) return SpeechHandoffResult.Unaligned("existing progress unreadable")

        val existing = existingLoad.getOrNull()
        if (existing != null && (speechUpdatedAtMs == null || speechUpdatedAtMs <= existing.updatedAt)) {
            return SpeechHandoffResult.PreservedNewerOrExisting
        }

        if (pageCountRequested) {
            if (actualPageCount == null || actualPageCount < 1 ||
                actualPageCount != record.pageCount || record.page !in 1..actualPageCount
            ) {
                return SpeechHandoffResult.Unaligned("page count mismatch or unreadable")
            }
        } else if (record.pageCount < 1 || record.page !in 1..record.pageCount) {
            return SpeechHandoffResult.Unaligned("invalid saved page coordinates")
        }

        val verifiedSelection = if (extractSelection != null) {
            val extracted = try {
                extractSelection(bundleSourcePath, record.page)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            } ?: return SpeechHandoffResult.Unaligned("could not extract page selection")
            if (extracted.uncertain || extracted.text.isBlank()) {
                return SpeechHandoffResult.Unaligned("uncertain reading order or blank page")
            }
            val speechPage = try {
                PdfSpeechPage.from(extracted)
            } catch (_: Exception) {
                null
            } ?: return SpeechHandoffResult.Unaligned("page has no valid sentences")
            if (!speechPage.matchesRecord(record)) {
                return SpeechHandoffResult.Unaligned("saved speech record does not match extracted page")
            }
            extracted
        } else {
            null
        }

        val aligned = alignPdfSpeechToBundle(
            record = record,
            manifest = manifest,
            bundleDir = bundleDir,
            storage = storage,
            verifiedSelection = verifiedSelection
        ) ?: return SpeechHandoffResult.Unaligned("could not uniquely align sentence in bundle")

        val targetPositionMs = if (aligned.isRenderedChapter) {
            aligned.startMs ?: return SpeechHandoffResult.Unaligned("rendered sentence missing timing")
        } else {
            0L
        }
        val targetSentenceSid = if (aligned.isRenderedChapter) null else aligned.sid

        if (existing != null &&
            existing.chapterIndex == aligned.chapterIndex &&
            existing.positionMs == targetPositionMs &&
            existing.sentenceSid == targetSentenceSid
        ) {
            return SpeechHandoffResult.AlreadyAtPosition
        }

        val saved = try {
            repo.saveIfUnchanged(
                existing,
                ProgressEntity(manifest.id, aligned.chapterIndex, targetPositionMs, 0L, targetSentenceSid)
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
        if (saved.getOrNull() == false) return SpeechHandoffResult.PreservedNewerOrExisting
        return if (saved.isSuccess) {
            SpeechHandoffResult.Written(
                chapterIndex = aligned.chapterIndex,
                positionMs = targetPositionMs,
                sentenceSid = targetSentenceSid,
                page = aligned.page
            )
        } else {
            SpeechHandoffResult.Unaligned("failed to save book progress")
        }
    }

    private fun handoffViewport(
        manifest: Manifest,
        previewSessionId: String,
        rawSessionId: String,
        previewPage: Int?,
        actualPageCount: Int?,
        alignedSpeechPage: Int?,
        hasOtherBookProgress: Boolean,
        noPreviewSpeech: Boolean,
        sessionState: PdfHandoffSessionState
    ): ViewportHandoffResult {
        val bookKey = bookViewportKey(manifest) ?: return ViewportHandoffResult.NoPreviewViewport
        val drawn = sessionState.lastDrawn
        val savedPreview = drawn ?: parseSavedPdfViewport(viewportPrefs.getString(previewSessionId, null))
        val durableRecentPage = if (recentPrefs.getString("id", null) == rawSessionId) {
            recentPrefs.getInt("page", -1).takeIf { it >= 1 }
        } else {
            null
        }
        val observedPage = drawn?.page ?: previewPage?.takeIf { it >= 1 } ?: durableRecentPage

        val validSaved = savedPreview?.takeIf { actualPageCount == null || it.page in 1..actualPageCount }
        val validObserved = observedPage?.takeIf { actualPageCount == null || it in 1..actualPageCount }

        val candidate = when {
            validSaved != null -> {
                val moved = validObserved != null && validObserved != validSaved.page
                val base = if (moved) validSaved.at(validObserved!!) else validSaved
                val keepFollow = if (!base.following) {
                    false
                } else {
                    (alignedSpeechPage != null && base.page == alignedSpeechPage) ||
                        (!moved && base.page == 1 && !hasOtherBookProgress && noPreviewSpeech)
                }
                if (base.following == keepFollow) base else base.copy(following = keepFollow)
            }
            validObserved != null -> {
                val keepFollow = (alignedSpeechPage != null && validObserved == alignedSpeechPage) ||
                    (validObserved == 1 && !hasOtherBookProgress && noPreviewSpeech)
                PdfViewport(page = validObserved, following = keepFollow)
            }
            else -> null
        } ?: return ViewportHandoffResult.NoPreviewViewport

        val existingBookRaw = viewportPrefs.getString(bookKey, null)
        if (existingBookRaw != null && existingBookRaw != sessionState.lastWrittenBookViewport) {
            return ViewportHandoffResult.PreservedExisting
        }

        val encoded = candidate.encode()
        viewportPrefs.edit().putString(bookKey, encoded).apply()
        sessionState.lastWrittenBookViewport = encoded
        return ViewportHandoffResult.Written(bookKey, candidate)
    }

    private suspend fun verifyPreviewAgainstBundleSource(
        openPreviewSource: () -> InputStream?,
        bundleSourcePath: String,
        expectedSha256: String
    ): Boolean {
        val coroutineContext = currentCoroutineContext()
        coroutineContext.ensureActive()
        return try {
            val previewStream = openPreviewSource() ?: return false
            previewStream.use { previewIn ->
                val bundleStream = storage.openInput(bundleSourcePath) ?: return false
                bundleStream.use { bundleIn ->
                    verifyExactSourceStreams(previewIn, bundleIn, expectedSha256) {
                        coroutineContext.ensureActive()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun readVerifiedPageCount(
        readPageCount: (suspend (String) -> Int)?,
        bundleSourcePath: String
    ): Int? {
        if (readPageCount == null) return null
        return try {
            readPageCount(bundleSourcePath).takeIf { it >= 1 }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun safeStorageExists(path: String): Boolean =
        try {
            storage.exists(path)
        } catch (_: Exception) {
            false
        }
}

internal fun previewRawSessionId(viewportId: String?): String? {
    if (viewportId.isNullOrBlank() || !viewportId.startsWith(PREVIEW_VIEWPORT_PREFIX)) return null
    return viewportId.removePrefix(PREVIEW_VIEWPORT_PREFIX).takeIf { it.isNotBlank() }
}

internal fun previewViewportKey(rawSessionId: String): String =
    "$PREVIEW_VIEWPORT_PREFIX$rawSessionId"

internal fun bookViewportKey(manifest: Manifest): String? {
    if (manifest.type != "pdf") return null
    val source = manifest.source ?: return null
    if (source.omitted == true || source.file.isNullOrBlank()) return null
    val sha = source.sha256 ?: return null
    if (!isHexSha256(sha)) return null
    return "book:${manifest.id}:$sha"
}

internal fun isFullDevicePdfManifest(
    manifest: Manifest,
    expectedBookId: String,
    expectedSha256: String
): Boolean {
    if (manifest.specVersion != "2.0") return false
    if (manifest.type != "pdf") return false
    if (manifest.id != expectedBookId) return false
    if (manifest.chapters.isEmpty()) return false
    if (manifest.chapters.any { it.sourceIndex != null }) return false
    val source = manifest.source ?: return false
    if (source.omitted == true || source.file.isNullOrBlank()) return false
    val manifestSha = source.sha256 ?: return false
    if (!isHexSha256(manifestSha) || !manifestSha.equals(expectedSha256, ignoreCase = true)) {
        return false
    }
    return manifest.id == DeviceBookIds.idForSha256(manifestSha)
}

internal fun parseSavedPdfViewport(value: String?): PdfViewport? {
    if (value.isNullOrBlank()) return null
    return runCatching {
        val fields = value.split('|')
        require(fields.size in 8..9)
        PdfViewport(
            page = fields[0].toInt().also { require(it >= 1) },
            zoom = fields[1].toFloat().also { require(it.isFinite() && it in 1f..5f) },
            crop = fields[2].toInt().also { require(it in 0..20) },
            x = fields[3].toFloat().also { require(it.isFinite() && it in 0f..1f) },
            y = fields[4].toFloat().also { require(it.isFinite() && it in 0f..1f) },
            paged = fields[5].toBooleanStrict(),
            night = fields[6].toBooleanStrict(),
            following = fields[7].toBooleanStrict(),
            paper = fields.getOrNull(8)?.let(PdfPaper::valueOf) ?: PdfPaper.Default
        )
    }.getOrNull()
}

internal fun clearRecentPreviewIfSession(
    recentPrefs: SharedPreferences,
    rawSessionId: String
): Boolean {
    if (rawSessionId.isBlank()) return false
    if (recentPrefs.getString("id", null) != rawSessionId) return false
    // Keep "ownedGrants" intact so PickedDocument.clearStale() can release persisted URI grants.
    recentPrefs.edit()
        .remove("id")
        .remove("page")
        .remove("stamp")
        .remove("uri")
        .remove("name")
        .remove("pendingUri")
        .remove("pendingName")
        .apply()
    return true
}

/**
 * Verifies byte-for-byte equality and SHA-256 of [previewStream] and [bundleStream] in a
 * single 8 KiB streaming pass. Rejects empty streams, length differences, any byte mismatch,
 * and SHA-256 mismatches.
 */
internal fun verifyExactSourceStreams(
    previewStream: InputStream,
    bundleStream: InputStream,
    expectedSha256: String,
    checkActive: () -> Unit = {}
): Boolean {
    if (!isHexSha256(expectedSha256)) return false
    val digest = MessageDigest.getInstance("SHA-256")
    val previewBuf = ByteArray(8192)
    val bundleBuf = ByteArray(8192)
    var totalBytes = 0L
    while (true) {
        checkActive()
        val previewRead = readChunk(previewStream, previewBuf)
        val bundleRead = readChunk(bundleStream, bundleBuf)
        if (previewRead != bundleRead) return false
        if (previewRead == 0) break
        for (i in 0 until previewRead) {
            if (previewBuf[i] != bundleBuf[i]) return false
        }
        digest.update(previewBuf, 0, previewRead)
        totalBytes += previewRead
    }
    if (totalBytes <= 0L) return false
    val computed = digest.digest().toHexLower()
    return computed.equals(expectedSha256, ignoreCase = true)
}

/**
 * Maps a persisted preview [record] to an exact, unique sentence in the bundle by loading
 * at most one chapter JSON at a time through [BundleStorage].
 */
internal suspend fun alignPdfSpeechToBundle(
    record: PdfSpeechResumeRecord,
    manifest: Manifest,
    bundleDir: String,
    storage: BundleStorage,
    verifiedSelection: PdfSelection? = null
): AlignedPdfSpeech? {
    if (record.pageCount < 1 || record.page !in 1..record.pageCount || record.sid < 1) return null
    if (record.rangeStart < 0 || record.rangeEnd < record.rangeStart) return null
    if (!isHexSha256(record.pageHash) || !isHexSha256(record.sentenceHash)) return null

    val pageMatch = findUniquePageInBundle(manifest, bundleDir, storage, record.page) ?: return null
    val sentence = if (verifiedSelection != null) {
        alignWithVerifiedSelection(record, verifiedSelection, pageMatch.blocks)
    } else {
        alignWithReconstructedChapterPage(record, pageMatch.blocks)
    } ?: return null

    if (sentence.sid < 1 || sentence.text.isBlank()) return null
    return if (pageMatch.isRenderedChapter) {
        val startMs = sentence.startMs ?: return null
        if (startMs < 0L) return null
        AlignedPdfSpeech(
            chapterIndex = pageMatch.chapterIndex,
            sid = sentence.sid,
            startMs = startMs,
            isRenderedChapter = true,
            page = record.page
        )
    } else {
        AlignedPdfSpeech(
            chapterIndex = pageMatch.chapterIndex,
            sid = sentence.sid,
            startMs = null,
            isRenderedChapter = false,
            page = record.page
        )
    }
}

private data class PageChapterMatch(
    val chapterIndex: Int,
    val isRenderedChapter: Boolean,
    val blocks: List<List<Sentence>>
)

private suspend fun findUniquePageInBundle(
    manifest: Manifest,
    bundleDir: String,
    storage: BundleStorage,
    targetPage: Int
): PageChapterMatch? {
    var found: PageChapterMatch? = null
    for ((index, chapterInfo) in manifest.chapters.withIndex()) {
        currentCoroutineContext().ensureActive()
        val textPath = BundleValidator.safeJoin(bundleDir, chapterInfo.text) ?: return null
        val chapter = ChapterTextLoader.load(storage, textPath).getOrNull() ?: return null
        var minPageInChapter: Int? = null
        val matchingBlocks = ArrayList<List<Sentence>>()
        for (block in chapter.blocks) {
            val onPage = ArrayList<Sentence>()
            for (sentence in block.sentences) {
                val p = sentence.page
                if (p != null && (minPageInChapter == null || p < minPageInChapter!!)) {
                    minPageInChapter = p
                }
                if (p == targetPage) onPage.add(sentence)
            }
            if (onPage.isNotEmpty()) matchingBlocks.add(onPage)
        }
        if (matchingBlocks.isNotEmpty()) {
            if (found != null) return null
            found = PageChapterMatch(
                chapterIndex = index,
                isRenderedChapter = chapter.durationMs != null,
                blocks = matchingBlocks
            )
        } else if (found != null && minPageInChapter != null && minPageInChapter!! > targetPage) {
            break
        }
    }
    return found
}

private data class CompactSentenceSpan(
    val blockIndex: Int,
    val sentence: Sentence,
    val compactStart: Int,
    val compactEnd: Int
)

private fun alignWithVerifiedSelection(
    record: PdfSpeechResumeRecord,
    selection: PdfSelection,
    blocks: List<List<Sentence>>
): Sentence? {
    val pageText = selection.text
    if (record.rangeStart !in pageText.indices || record.rangeEnd !in record.rangeStart..pageText.lastIndex) {
        return null
    }
    val compactSelection = pageText.filterNot { StructureCleaner.isEpubSpace(it) }
    if (compactSelection.isEmpty()) return null

    val spans = ArrayList<CompactSentenceSpan>()
    val compactChapter = StringBuilder(compactSelection.length)
    for ((bIdx, blockSentences) in blocks.withIndex()) {
        for (sentence in blockSentences) {
            val start = compactChapter.length
            for (ch in sentence.text) {
                if (!StructureCleaner.isEpubSpace(ch)) compactChapter.append(ch)
            }
            val end = compactChapter.length
            spans.add(CompactSentenceSpan(bIdx, sentence, start, end))
        }
    }
    if (compactChapter.toString() != compactSelection) return null

    var targetStart = 0
    for (i in 0 until record.rangeStart) {
        if (!StructureCleaner.isEpubSpace(pageText[i])) targetStart++
    }
    var targetLen = 0
    for (i in record.rangeStart..record.rangeEnd) {
        if (!StructureCleaner.isEpubSpace(pageText[i])) targetLen++
    }
    if (targetLen <= 0) return null
    val targetEnd = targetStart + targetLen

    val exactMatches = spans.filter { it.compactStart == targetStart && it.compactEnd == targetEnd }
    if (exactMatches.size == 1) {
        val candidate = exactMatches.single().sentence
        val trimmed = candidate.text.trim { StructureCleaner.isEpubSpace(it) }
        return candidate.takeIf { trimmed.isNotEmpty() && sha256Hex(trimmed) == record.sentenceHash }
    }
    if (exactMatches.size > 1) return null

    val splitRuns = ArrayList<Pair<Int, Int>>()
    for (i in spans.indices) {
        if (spans[i].compactStart != targetStart) continue
        val blockIdx = spans[i].blockIndex
        for (j in i + 1 until spans.size) {
            if (spans[j].blockIndex != blockIdx) break
            if (spans[j].compactEnd == targetEnd) {
                splitRuns.add(i to j)
            } else if (spans[j].compactEnd > targetEnd) {
                break
            }
        }
    }
    if (splitRuns.size != 1) return null
    val (firstIdx, lastIdx) = splitRuns.single()
    val joined = spans.subList(firstIdx, lastIdx + 1)
        .joinToString("") { it.sentence.text }
        .trim { StructureCleaner.isEpubSpace(it) }
    return spans[firstIdx].sentence.takeIf { joined.isNotEmpty() && sha256Hex(joined) == record.sentenceHash }
}

private data class ReconstructedSpan(
    val blockIndex: Int,
    val sentence: Sentence,
    val trimStart: Int,
    val trimEnd: Int
)

private fun alignWithReconstructedChapterPage(
    record: PdfSpeechResumeRecord,
    blocks: List<List<Sentence>>
): Sentence? {
    val out = StringBuilder()
    val rawSpans = ArrayList<Triple<Int, Sentence, IntRange>>()
    val blockBounds = ArrayList<IntRange>()

    for ((bIdx, blockSentences) in blocks.withIndex()) {
        if (bIdx > 0) out.append("\n\n")
        val blockStart = out.length
        for (sentence in blockSentences) {
            val start = out.length
            out.append(sentence.text)
            val end = out.length
            rawSpans.add(Triple(bIdx, sentence, start until end))
        }
        while (out.length > blockStart && StructureCleaner.isEpubSpace(out[out.length - 1])) {
            out.setLength(out.length - 1)
        }
        blockBounds.add(blockStart until out.length)
    }

    val pageText = out.toString()
    if (pageText.isEmpty() || sha256Hex(pageText) != record.pageHash) return null
    if (record.rangeStart !in pageText.indices || record.rangeEnd !in record.rangeStart..pageText.lastIndex) {
        return null
    }
    val slice = pageText.substring(record.rangeStart..record.rangeEnd)
    if (slice.isBlank() || sha256Hex(slice) != record.sentenceHash) return null

    val previewRanges = sentenceRangesForCleanedPage(pageText)
    if (record.sid !in 1..previewRanges.size) return null
    if (previewRanges[record.sid - 1] != record.rangeStart..record.rangeEnd) return null

    val trimmedSpans = ArrayList<ReconstructedSpan>(rawSpans.size)
    for ((bIdx, sentence, rawRange) in rawSpans) {
        val blockEnd = blockBounds[bIdx].last + 1
        var trimStart = rawRange.first
        var trimEnd = minOf(rawRange.last, blockEnd - 1)
        while (trimStart <= trimEnd && StructureCleaner.isEpubSpace(pageText[trimStart])) trimStart++
        while (trimEnd >= trimStart && StructureCleaner.isEpubSpace(pageText[trimEnd])) trimEnd--
        if (trimStart > trimEnd) return null
        trimmedSpans.add(ReconstructedSpan(bIdx, sentence, trimStart, trimEnd))
    }

    val exactMatches = trimmedSpans.filter {
        it.trimStart == record.rangeStart && it.trimEnd == record.rangeEnd
    }
    if (exactMatches.size == 1) return exactMatches.single().sentence
    if (exactMatches.size > 1) return null

    val splitRuns = ArrayList<Pair<Int, Int>>()
    for (i in trimmedSpans.indices) {
        if (trimmedSpans[i].trimStart != record.rangeStart) continue
        val blockIdx = trimmedSpans[i].blockIndex
        for (j in i + 1 until trimmedSpans.size) {
            if (trimmedSpans[j].blockIndex != blockIdx) break
            if (trimmedSpans[j].trimEnd == record.rangeEnd) {
                splitRuns.add(i to j)
            } else if (trimmedSpans[j].trimEnd > record.rangeEnd) {
                break
            }
        }
    }
    if (splitRuns.size != 1) return null
    return trimmedSpans[splitRuns.single().first].sentence
}

/** Mirrors [PdfSelection]'s sentence segmentation over cleaned paragraph-separated page text. */
private fun sentenceRangesForCleanedPage(cleaned: String): List<IntRange> {
    if (cleaned.isEmpty()) return emptyList()
    val ranges = ArrayList<IntRange>()
    var paraStart = 0
    while (paraStart < cleaned.length) {
        val breakAt = cleaned.indexOf("\n\n", paraStart)
        val paraEnd = if (breakAt < 0) cleaned.length else breakAt
        if (paraEnd > paraStart) {
            val para = cleaned.substring(paraStart, paraEnd)
            val split = SentenceSplitter.splitParagraph(para)
            var cursor = paraStart
            for (entry in split) {
                val rawStart = cursor
                val rawEnd = cursor + entry.text.length
                cursor = rawEnd
                var trimStart = rawStart
                var trimEnd = rawEnd - 1
                while (trimStart <= trimEnd && StructureCleaner.isEpubSpace(cleaned[trimStart])) trimStart++
                while (trimEnd >= trimStart && StructureCleaner.isEpubSpace(cleaned[trimEnd])) trimEnd--
                if (trimStart <= trimEnd) ranges.add(trimStart..trimEnd)
            }
        }
        paraStart = if (breakAt < 0) cleaned.length else breakAt + 2
    }
    return ranges
}

private fun readChunk(input: InputStream, buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
        val read = input.read(buffer, total, buffer.size - total)
        if (read < 0) break
        total += read
    }
    return total
}

private val HANDOFF_HEX_DIGITS = "0123456789abcdef".toCharArray()

private fun ByteArray.toHexLower(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HANDOFF_HEX_DIGITS[v ushr 4]
        out[i * 2 + 1] = HANDOFF_HEX_DIGITS[v and 0x0F]
    }
    return String(out)
}

private fun isHexSha256(value: String): Boolean {
    if (value.length != 64) return false
    for (i in 0 until 64) {
        val c = value[i]
        if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') return false
    }
    return true
}
