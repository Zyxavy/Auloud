package app.auloud.player.ingest

import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.LibraryRepository
import app.auloud.player.storage.BundleStorage
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Which pass of the import a progress event belongs to (the screen owns the labels). */
enum class ImportPhase { Structure, Preparing, Saving, Checking }

/**
 * IN7: import progress for the EPUB and PDF import pipelines.
 *
 * [chaptersDone] runs 1..[totalChapters] within each pass ([phase]);
 * during [ImportPhase.Structure] the counter is spine documents read, not
 * chapters, and [chapterTitle] is blank. Otherwise [chapterIndex] is the
 * chapter just finished and [chapterTitle] its title. [phase] is null for
 * PDF page-range events. Callbacks run on the import dispatcher thread
 * (IO); IN8 forwards them to Main. [onProgress] fires while chapter files
 * land (Saving); [onPrepareProgress] fires during the structure pass, while
 * chapters split/tag (Preparing) and while they self-check (Checking), so
 * the screen moves from the first moment instead of going silent for the
 * whole upfront pass on big books.
 */
data class ImportProgress(
    val chapterIndex: Int,
    val chaptersDone: Int,
    val totalChapters: Int,
    val chapterTitle: String,
    val phase: ImportPhase? = null
)

/**
 * IN7: import report for one imported book.
 *
 * [chapters] and [words] count the written book ([words] sums
 * [IngestChapter.wordCount]); [drops] is the IN4 structure drop log in
 * order (container warnings first, each naming the file and the reason);
 * [warnings] holds the IN5 alignment and IN6 dialogue notices in chapter
 * order; [elapsedMs] is `end - start` on the injected clock.
 */
data class ImportReport(
    val bookId: String,
    val bundleDir: String,
    val title: String,
    val author: String?,
    val chapters: Int,
    val words: Int,
    val drops: List<String>,
    val warnings: List<String>,
    val elapsedMs: Long
)

/**
 * IN7: outcome of [IngestPipeline.importEpub].
 *
 * Coroutine cancellation is NOT an outcome: a cancelled import throws
 * [CancellationException] after deleting every residue (temp folder,
 * final folder when the rename already happened, no library row).
 */
sealed interface IngestOutcome {
    /** Import finished: book on disk, library row upserted. */
    data class Imported(val report: ImportReport) : IngestOutcome

    /** Fast reject: a book with the same source hash is already imported. */
    data class Duplicate(val bookId: String, val bundleDir: String) : IngestOutcome

    /** Import failed: every entry names the file and the rule broken. */
    data class Failed(val errors: List<String>) : IngestOutcome
}

/**
 * IN7: EPUB import pipeline composing IN3-IN6 with a spec 2.0 writer
 * (Slice 9).
 *
 * Flow for [importEpub]: hash the source, reject duplicates by hash
 * BEFORE doing work, read the container (IN3), clean structure (IN4),
 * split sentences (IN5), tag dialogue (IN6), write the unrendered book
 * to a temp folder inside [booksRoot], self-validate the temp folder
 * with IN1's validator and loaders, atomically rename to the final
 * folder (`<booksRoot>/<bookId>`), and upsert the library row.
 *
 * Storage writes go through [BundleStorage] (D-081): the book folder
 * layout (`manifest.json`, `source/book.epub`, `text/chNNN.json`,
 * `cover.jpg`) matches every other bundle, so the library, the
 * validator and Slice 10 rendering work unchanged. The final folder is
 * named by the deterministic device id, so a re-import lands on the same
 * path and the duplicate scan finds it by hash first.
 *
 * Cancellation is cooperative between chapters (each written chapter is
 * a checkpoint via [ensureActive]); a cancelled import leaves no
 * folder, no library row and no temp residue. Everything runs on
 * [ioDispatcher] (default `Dispatchers.IO`), never the caller's thread.
 * Concurrent imports of the SAME book are serialized by [ImportLocks]
 * (IN8, keyed by source hash): the waiter blocks until the first import
 * finishes, then reports `Duplicate`. A rename refusal stays a shaped
 * `Failed` as defense in depth.
 *
 * API 24 safe: `java.io.File` for the source EPUB only (the picker hands
 * a file), `java.text` for the timestamp, coroutines for threading. No
 * `java.time`, no Android classes besides the storage interface.
 */
object IngestPipeline {

    /**
     * In-progress marker inside a staged book dir (written before the
     * move, removed after self-check). Rescan skips marked dirs quietly
     * and the reader reports preparing chapters; a marker at startup
     * means a dead import and the book goes (same promise as the temp
     * sweep: failed imports leave nothing).
     */
    const val IMPORTING_FILENAME = ".importing"

    /**
     * Imports [epubFile] into [booksRoot].
     *
     * @param clock epoch millis source for [ImportReport.elapsedMs] and
     * the manifest `created_at` (injectable, so tests never assert on
     * the wall clock).
     * @param onProgress per-chapter completion callback (IO thread,
     * write phase only).
     * @param onPrepareProgress progress callback (IO thread) for the
     * structure pass (per spine document), the split/tag pass and the
     * self-check pass (per chapter); default silent, so the write-phase
     * event counts asserted in tests never change.
     * @param readBook container-read seam (default IN3, injectable).
     * @param readSpine optional spine-bytes seam; default reads from one shared archive.
     */
    suspend fun importEpub(
        epubFile: File,
        booksRoot: String,
        storage: BundleStorage,
        library: LibraryRepository,
        clock: () -> Long = System::currentTimeMillis,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onProgress: suspend (ImportProgress) -> Unit = {},
        onPrepareProgress: suspend (ImportProgress) -> Unit = {},
        displayName: String = epubFile.name,
        readBook: (File, String) -> Result<EpubBook> = { file, sha -> EpubContainerReader.read(file, sha) },
        readSpine: ((File, String) -> Result<ByteArray>)? = null
    ): IngestOutcome = withContext(ioDispatcher) {
        val startMs = clock()
        // First event before hashing the file, so "Starting..." is replaced at once.
        onPrepareProgress(ImportProgress(0, 0, 0, "", ImportPhase.Structure))
        val sha = hashSource(epubFile)
            ?: return@withContext IngestOutcome.Failed(
                listOf("$displayName: cannot read source file (missing EPUB)")
            )
        return@withContext importStructured(
            sourceFile = epubFile,
            sha = sha,
            prepareHead = { report ->
                val book = readBook(epubFile, sha).getOrElse { cause ->
                    // The reader names the scratch file; the user knows the picked name.
                    return@importStructured HeadResult.Failed(
                        listOf(
                            cause.message?.replace(epubFile.name, displayName)
                                ?: "$displayName: cannot read EPUB (unknown error)"
                        )
                    )
                }
                HeadResult.Ready(
                    StructuredHead(
                        title = book.title,
                        author = book.author,
                        language = book.language,
                        coverBytes = EpubContainerReader.readCoverBytes(epubFile, book),
                        structure = SpineReader(epubFile).use { spines ->
                            EpubStructurePipeline.ingest(
                                epubFile,
                                book,
                                onDocument = { done, total ->
                                    report(ImportProgress(done, done, total, "", ImportPhase.Structure))
                                }
                            ) { file, entry ->
                                readSpine?.invoke(file, entry) ?: spines.read(entry)
                            }
                        }
                    )
                )
            },
            emptyMessage = "$displayName: no readable chapters " +
                "(every spine item was skipped or dropped)",
            sourceFileName = IngestWriter.SOURCE_REL,
            bundleType = "epub",
            booksRoot = booksRoot,
            storage = storage,
            library = library,
            clock = clock,
            startMs = startMs,
            onProgress = onProgress,
            onPrepareProgress = onPrepareProgress
        )
    }

    /**
     * PDF1: imports [pdfFile] into [booksRoot] (same staged book, same
     * contract as [importEpub]: manifest plus chapter one first, the row
     * early, the rest streaming behind). Pages become 20-page chapters
     * ([PdfStructure]); outline and heading splits stay a follow-up.
     * Empty (scanned) PDFs fail naming the file, never silently.
     */
    suspend fun importPdf(
        pdfFile: File,
        booksRoot: String,
        storage: BundleStorage,
        library: LibraryRepository,
        clock: () -> Long = System::currentTimeMillis,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onProgress: suspend (ImportProgress) -> Unit = {},
        onPrepareProgress: suspend (ImportProgress) -> Unit = {},
        displayName: String = pdfFile.name,
        appContext: android.content.Context? = null,
        openBook: (File) -> PdfBook = { openPdfBook(it, appContext) }
    ): IngestOutcome = withContext(ioDispatcher) {
        val startMs = clock()
        val sha = hashSource(pdfFile)
            ?: return@withContext IngestOutcome.Failed(
                listOf("$displayName: cannot read source file (missing PDF)")
            )
        return@withContext importStructured(
            sourceFile = pdfFile,
            sha = sha,
            prepareHead = { reportRange ->
                val book = try {
                    openBook(pdfFile)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@importStructured HeadResult.Failed(
                        listOf("$displayName: cannot read PDF (${e.message})")
                    )
                } catch (e: OutOfMemoryError) {
                    return@importStructured HeadResult.Failed(
                        listOf("$displayName: PDF is too complex to read on this device (out of memory)")
                    )
                }
                try {
                    val chapters = try {
                        PdfStructure.chapters(book, reportRange)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        return@importStructured HeadResult.Failed(
                            listOf("$displayName: cannot read PDF (${e.message})")
                        )
                    } catch (e: OutOfMemoryError) {
                        return@importStructured HeadResult.Failed(
                            listOf("$displayName: PDF is too complex to read on this device (out of memory)")
                        )
                    }
                    val title = book.title?.takeIf { it.isNotBlank() }
                        ?: displayName.replace(DOC_EXTENSION, "").ifBlank { displayName }
                    HeadResult.Ready(
                        StructuredHead(
                            title = title,
                            author = book.author,
                            language = null,
                            coverBytes = null,
                            structure = StructureResult(chapters = chapters, drops = emptyList())
                        )
                    )
                } finally {
                    try {
                        book.close()
                    } catch (_: Exception) {
                    }
                }
            },
            emptyMessage = "$displayName: no readable chapters " +
                "(empty pages or a scanned PDF without a text layer?)",
            sourceFileName = IngestWriter.SOURCE_PDF_REL,
            bundleType = "pdf",
            booksRoot = booksRoot,
            storage = storage,
            library = library,
            clock = clock,
            startMs = startMs,
            onProgress = onProgress,
            onPrepareProgress = onPrepareProgress
        )
    }
    /**
     * Container-read output for [importStructured]: everything the shared
     * tail needs that differs per format. Built inside the per-book lock,
     * after the duplicate check, so a duplicate never pays for it.
     */
    private data class StructuredHead(
        val title: String,
        val author: String?,
        val language: String?,
        val coverBytes: ByteArray?,
        val structure: StructureResult
    )

    private sealed interface HeadResult {
        data class Ready(val head: StructuredHead) : HeadResult
        data class Failed(val errors: List<String>) : HeadResult
    }

    /**
     * Shared staged tail for [importEpub] and [importPdf]: split/tag with
     * prepare progress, manifest plus source plus cover plus chapter one,
     * move, early row upsert (the book opens here), remaining chapters
     * streaming behind, self-check, marker removal. Same files either
     * way; only the head (container read, title, source name, bundle
     * type) differs per format.
     */
    private suspend fun CoroutineScope.importStructured(
        sourceFile: File,
        sha: String,
        prepareHead: suspend (suspend (ImportProgress) -> Unit) -> HeadResult,
        emptyMessage: String,
        sourceFileName: String,
        bundleType: String,
        booksRoot: String,
        storage: BundleStorage,
        library: LibraryRepository,
        clock: () -> Long,
        startMs: Long,
        onProgress: suspend (ImportProgress) -> Unit,
        onPrepareProgress: suspend (ImportProgress) -> Unit
    ): IngestOutcome {
        val bookId = DeviceBookIds.idForSha256(sha)
        val finalDir = join(booksRoot, bookId)
        val temp = join(booksRoot, ".tmp-$bookId")
        var tempDir: String? = null
        var movedDir: String? = null
        var rowBookId: String? = null
        try {
            tempDir = temp
            return ImportLocks.withBookLock(bookId) {
                findDuplicate(storage, booksRoot, sha)?.let { existing ->
                    return@withBookLock IngestOutcome.Duplicate(existing.first, existing.second)
                }

                val head = when (val resolved = prepareHead(onPrepareProgress)) {
                    is HeadResult.Failed -> return@withBookLock IngestOutcome.Failed(resolved.errors)
                    is HeadResult.Ready -> resolved.head
                }
                val title = head.title
                val author = head.author
                val language = head.language
                val coverBytes = head.coverBytes
                val structure = head.structure
                if (structure.chapters.isEmpty()) {
                    return@withBookLock IngestOutcome.Failed(listOf(emptyMessage))
                }

                // A stale temp folder from a crashed process (same deterministic
                // name) is removed before writing, so crash residue can never
                // merge with a fresh import.
                storage.deleteRecursively(temp)

                val warnings = ArrayList<String>()
                val dialogues = LinkedHashMap<Int, ChapterDialogue>()
                val total = structure.chapters.size
                var prepared = 0
                for (chapter in structure.chapters) {
                    this.ensureActive()
                    val split = SentenceSplitter.splitChapter(chapter, warnings)
                    dialogues[chapter.index] = DialogueTagger.tagChapter(chapter, split, warnings)
                    prepared++
                    onPrepareProgress(
                        ImportProgress(
                            chapterIndex = chapter.index,
                            chaptersDone = prepared,
                            totalChapters = total,
                            chapterTitle = chapter.title,
                            phase = ImportPhase.Preparing
                        )
                    )
                }
                val manifestInput = IngestWriter.ManifestInput(
                    bookId = bookId,
                    title = title,
                    author = author,
                    language = language,
                    sha256Hex = sha,
                    coverRel = if (coverBytes != null) IngestWriter.COVER_REL else null,
                    chapters = structure.chapters.map { chapter ->
                        IngestWriter.ChapterEntry(
                            index = chapter.index,
                            title = chapter.title,
                            textRel = IngestWriter.chapterRel(chapter.index, total)
                        )
                    },
                    createdAt = formatCreatedAt(startMs),
                    sourceFile = sourceFileName,
                    type = bundleType
                )

            var done = 0
            val manifest: Manifest = IngestWriter.buildManifestModel(manifestInput)
            suspend fun emitWritten(chapter: IngestChapter) {
                this.ensureActive()
                done++
                onProgress(
                    ImportProgress(
                        chapterIndex = chapter.index,
                        chaptersDone = done,
                        totalChapters = total,
                        chapterTitle = chapter.title,
                        phase = ImportPhase.Saving
                    )
                )
            }
            fun writeChapterTo(dir: String, chapter: IngestChapter) {
                val dialogue = dialogues[chapter.index]
                    ?: throw IOException(
                        "text/${IngestWriter.chapterRel(chapter.index, total)}: " +
                            "missing dialogue tags for chapter ${chapter.index} (internal error)"
                    )
                val rel = IngestWriter.chapterRel(chapter.index, total)
                storage.writeText(
                    join(dir, rel),
                    IngestWriter.renderChapterJson(chapter, dialogue)
                )
            }
            try {
                // Staged import (fast open): the marker names the
                // in-progress book for rescan; the manifest, source and
                // first chapter land before the move, so the book opens
                // while the rest streams behind. Same files as the old
                // order, only sooner.
                storage.writeText(join(temp, IMPORTING_FILENAME), bookId)
                storage.writeText(
                    join(temp, IngestWriter.MANIFEST_REL),
                    IngestWriter.renderManifestJson(manifestInput)
                )
                storage.copySourceFile(sourceFile.absolutePath, join(temp, sourceFileName))
                if (coverBytes != null) {
                    storage.writeBytes(join(temp, IngestWriter.COVER_REL), coverBytes)
                }
                val first = structure.chapters.firstOrNull()
                    ?: return@withBookLock failAndClean(storage, temp, "no chapters to write")
                writeChapterTo(temp, first)
                emitWritten(first)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                return@withBookLock failAndClean(storage, temp, e.message ?: "cannot write book")
            } catch (e: Exception) {
                return@withBookLock failAndClean(
                    storage, temp, e.message ?: "cannot write book"
                )
            }

            this.ensureActive()
            try {
                storage.movePath(temp, finalDir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withBookLock failAndClean(
                    storage, temp, e.message ?: "cannot move book into place"
                )
            }
            movedDir = finalDir

            this.ensureActive()
            // Set before the upsert: a cancel mid-upsert may leave the row behind.
            rowBookId = bookId
            val upserted = library.importBundle(finalDir, manifest)
            if (upserted.isFailure) {
                val reason = upserted.exceptionOrNull()?.message ?: "library upsert failed"
                storage.deleteRecursively(finalDir)
                movedDir = null
                rowBookId = null
                return@withBookLock IngestOutcome.Failed(listOf(reason))
            }

            // The book is openable from here (manifest, source, chapter
            // one); the remaining chapters stream into the final dir
            // with the same per-chapter progress as before.
            try {
                for (chapter in structure.chapters.drop(1)) {
                    this.ensureActive()
                    writeChapterTo(finalDir, chapter)
                    emitWritten(chapter)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                return@withBookLock failAndCleanFinal(
                    storage, library, bookId, finalDir,
                    e.message ?: "cannot write book"
                )
            } catch (e: Exception) {
                return@withBookLock failAndCleanFinal(
                    storage, library, bookId, finalDir,
                    e.message ?: "cannot write book"
                )
            }

            this.ensureActive()
            val problems = selfValidate(storage, finalDir, manifest) {
                onPrepareProgress(it.copy(phase = ImportPhase.Checking))
            }
            if (problems.isNotEmpty()) {
                return@withBookLock failAndCleanFinal(
                    storage, library, bookId, finalDir, problems
                )
            }
            storage.deleteRecursively(join(finalDir, IMPORTING_FILENAME))
            if (storage.exists(join(finalDir, IMPORTING_FILENAME))) {
                // A stuck marker would hide the book from rescan and the
                // reader forever; fail loud instead of shipping that.
                return@withBookLock failAndCleanFinal(
                    storage, library, bookId, finalDir,
                    "cannot clear the import marker (still importing)"
                )
            }

            IngestOutcome.Imported(
                ImportReport(
                    bookId = bookId,
                    bundleDir = finalDir,
                    title = title,
                    author = author,
                    chapters = total,
                    words = structure.chapters.sumOf { it.wordCount },
                    drops = structure.drops.toList(),
                    warnings = warnings.toList(),
                    elapsedMs = clock() - startMs
                )
            )
            }
        } catch (e: CancellationException) {
            if (tempDir != null) storage.deleteRecursively(tempDir)
            // Copy out: the lock body mutates movedDir through the
            // closure, so no smart cast applies here.
            val moved = movedDir
            if (moved != null) storage.deleteRecursively(moved)
            val row = rowBookId
            if (row != null) {
                // The coroutine is cancelled: a suspending delete would throw
                // at its first suspension point and leave a ghost row.
                withContext(NonCancellable) {
                    try {
                        library.deleteBook(row)
                    } catch (_: Exception) {
                    }
                }
            }
            throw e
        }
    }

    // Only a real document extension is dropped from a fallback title ("Vol. 2" stays).
    private val DOC_EXTENSION = Regex("\\.(pdf|epub)$", RegexOption.IGNORE_CASE)

    private fun hashSource(sourceFile: File): String? {
        return try {
            EpubContainerReader.sha256Hex(sourceFile)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Duplicate scan by source hash over the already-imported manifests
     * (fast reject before any chapter work). Returns the existing book id
     * plus bundle dir, or null. Unreadable entries are skipped (rescan
     * reports them); only storage-listing failure aborts the import.
     */
    private fun findDuplicate(
        storage: BundleStorage,
        booksRoot: String,
        sha: String
    ): Pair<String, String>? {
        val dirs = try {
            storage.listBundleDirs(booksRoot)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        for (dir in dirs) {
            val manifest = try {
                val text = storage.readText(join(dir, IngestWriter.MANIFEST_REL))
                BundleParser.parseText(text).getOrNull() ?: continue
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (manifest.source?.sha256?.lowercase() == sha.lowercase()) {
                return Pair(manifest.id, dir)
            }
        }
        return null
    }

    /**
     * Validates the temp book with IN1's validator (manifest rules plus
     * the chapter text-file checks through the storage seams) so only
     * conforming books ever reach the rename. Returns the error list
     * (empty means valid).
     */
    private suspend fun selfValidate(
        storage: BundleStorage,
        tempDir: String,
        manifest: Manifest,
        onChapterChecked: suspend (ImportProgress) -> Unit = {}
    ): List<String> {
        return try {
            // The validator hook is plain (shared with rescan callers);
            // record the order here, then emit on the suspend channel.
            val order = ArrayList<Int>()
            val problems = BundleValidator.validate(
                tempDir,
                manifest,
                storage::exists,
                storage::readText,
                storage::sizeBytes,
                onChapter = { order.add(it) },
                hashSource = true,
                openInput = storage::openInput
            )
            val titles = manifest.chapters.associate { it.index to it.title }
            for ((pos, index) in order.withIndex()) {
                onChapterChecked(
                    ImportProgress(
                        chapterIndex = index,
                        chaptersDone = pos + 1,
                        totalChapters = manifest.chapters.size,
                        chapterTitle = titles[index] ?: ""
                    )
                )
            }
            problems
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            listOf(
                "$tempDir: ${IngestWriter.MANIFEST_REL} self-check failed (${e.message})"
            )
        }
    }

    private fun failAndClean(
        storage: BundleStorage,
        tempDir: String,
        error: String
    ): IngestOutcome.Failed {
        storage.deleteRecursively(tempDir)
        return IngestOutcome.Failed(listOf(error))
    }

    private fun failAndClean(
        storage: BundleStorage,
        tempDir: String,
        errors: List<String>
    ): IngestOutcome.Failed {
        storage.deleteRecursively(tempDir)
        return IngestOutcome.Failed(errors)
    }

    /**
     * Failure after the early move: removes the partial book dir and,
     * best-effort, the library row the staged import already upserted,
     * so a failed import leaves neither files nor a row (the atomic
     * promise, kept across the staging).
     */
    private suspend fun failAndCleanFinal(
        storage: BundleStorage,
        library: LibraryRepository,
        bookId: String,
        finalDir: String,
        error: String
    ): IngestOutcome.Failed =
        failAndCleanFinal(storage, library, bookId, finalDir, listOf(error))

    private suspend fun failAndCleanFinal(
        storage: BundleStorage,
        library: LibraryRepository,
        bookId: String,
        finalDir: String,
        errors: List<String>
    ): IngestOutcome.Failed {
        storage.deleteRecursively(finalDir)
        try {
            library.deleteBook(bookId)
        } catch (_: Exception) {
        }
        return IngestOutcome.Failed(errors)
    }

    private fun formatCreatedAt(epochMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(epochMs))
    }

    private fun join(dir: String, rel: String): String =
        dir.trimEnd('/') + '/' + rel.trimStart('/')
}
