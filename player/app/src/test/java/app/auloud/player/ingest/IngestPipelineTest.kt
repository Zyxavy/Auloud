package app.auloud.player.ingest

import android.net.Uri
import android.util.Log
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressEntity
import app.auloud.player.data.ProgressRepository
import app.auloud.player.playback.StreamBuildResult
import app.auloud.player.playback.StreamChapterBuilder
import app.auloud.player.reader.UnrenderedReaderViewModel
import app.auloud.player.render.ChapterSpoolOutcome
import app.auloud.player.render.MemRenderVoiceStore
import app.auloud.player.render.MemSpoolIo
import app.auloud.player.render.RenderVoices
import app.auloud.player.render.ScriptedSpoolEngine
import app.auloud.player.render.SpoolRenderer
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.EngineRegistry
import app.auloud.player.tts.SpeakUtterance
import app.auloud.player.tts.StreamCore
import app.auloud.player.tts.StreamTtsDriver
import app.cash.turbine.test
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule

/**
 * IN7: pipeline and bundle writer tests (Slice 9, JVM only).
 *
 * End-to-end imports run over the real golden EPUBs through an
 * in-memory [BundleStorage] fake plus a map-backed [LibraryRepository]
 * fake: no Android framework, no Robolectric. Every written book is
 * proven conforming by reading it back with IN1's own validator and
 * chapter loader (pipeline writes, validator plus [ChapterTextLoader]
 * read).
 */
class IngestPipelineTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class MemStorage : BundleStorage {
        val files = mutableMapOf<String, ByteArray>()

        override fun listBundleDirs(root: String): List<String> {
            val prefix = root.trimEnd('/') + "/"
            return files.keys.mapNotNull { key ->
                if (!key.startsWith(prefix)) {
                    null
                } else {
                    val rest = key.removePrefix(prefix)
                    if ('/' !in rest) null else prefix + rest.substringBefore('/')
                }
            }.filter { dir ->
                files.keys.any { it == "$dir/manifest.json" }
            }.distinct().sorted()
        }

        override fun readText(path: String): String =
            files[path]?.toString(Charsets.UTF_8)
                ?: throw IOException("missing: $path")

        override fun exists(path: String): Boolean = files.containsKey(path)

        override fun openInput(path: String): java.io.InputStream? = files[path]?.inputStream()

        override fun audioUri(bundleDir: String, relPath: String): Uri =
            throw UnsupportedOperationException("not used by the pipeline")

        override fun coverUri(bundleDirPath: String, coverRel: String): String? = null

        override fun writeBytes(path: String, bytes: ByteArray) {
            files[path] = bytes.copyOf()
        }

        override fun copySourceFile(srcPath: String, dstPath: String) {
            val src = File(srcPath)
            if (!src.isFile) throw IOException("$srcPath: cannot read source file (missing EPUB)")
            files[dstPath] = src.readBytes()
        }

        override fun movePath(fromPath: String, toPath: String) {
            val fromPrefix = fromPath.trimEnd('/') + "/"
            val toPrefix = toPath.trimEnd('/') + "/"
            if (files.keys.any { it == toPath || it.startsWith(toPrefix) }) {
                throw IOException("$toPath: book folder already exists (duplicate import?)")
            }
            val moved = files.keys.filter { it == fromPath || it.startsWith(fromPrefix) }
            if (moved.isEmpty()) throw IOException("$toPath: cannot move temp folder into place")
            for (key in moved) {
                val rel = if (key == fromPath) "" else key.removePrefix(fromPrefix)
                files[toPrefix + rel] = files.remove(key)!!
            }
        }

        override fun deleteRecursively(path: String) {
            val prefix = path.trimEnd('/') + "/"
            files.keys.filter { it == path || it.startsWith(prefix) }.forEach { files.remove(it) }
        }

        fun keysUnder(root: String): List<String> {
            val prefix = root.trimEnd('/') + "/"
            return files.keys.filter { it.startsWith(prefix) }
        }
    }

    private class MemLibrary : LibraryRepository {
        val books = mutableMapOf<String, BookEntity>()
        var nowMs = 1000L
        var deleteChecksCancellation = false
        var afterStore: (suspend () -> Unit)? = null

        override fun books() = flowOf(books.values.toList())

        override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
            if (manifest.id.isBlank() || manifest.title.isBlank()) {
                return Result.failure(IllegalArgumentException("manifest.json: missing required field id/title"))
            }
            val existing = books[manifest.id]
            val book = BookEntity(
                id = manifest.id,
                title = manifest.title,
                author = manifest.author,
                bundlePath = bundleDir,
                coverPath = null,
                durationMs = manifest.chapters.sumOf { it.durationMs ?: 0L },
                addedAt = existing?.addedAt ?: nowMs,
                isMissing = false
            )
            books[manifest.id] = book
            afterStore?.invoke()
            return Result.success(book)
        }

        override suspend fun refreshMissing(presentBundleDirs: Collection<String>): Result<Unit> =
            Result.success(Unit)

        override suspend fun deleteBook(bookId: String): Result<Unit> {
            if (deleteChecksCancellation) kotlinx.coroutines.yield()
            if (!books.containsKey(bookId)) {
                return Result.failure(IllegalArgumentException("$bookId: book not in library (nothing to delete)"))
            }
            books.remove(bookId)
            return Result.success(Unit)
        }
    }

    private fun repoRoot(): File {
        val userDir = File(System.getProperty("user.dir") ?: ".")
        val direct = File(userDir, "../../spec/fixtures")
        if (direct.isDirectory) return direct.parentFile?.parentFile ?: userDir
        var cur: File? = userDir
        while (cur != null) {
            if (File(cur, "spec/fixtures").isDirectory) return cur
            cur = cur.parentFile
        }
        return userDir
    }

    private fun fixtureEpub(fixture: String): File {
        val epub = File(repoRoot(), "spec/fixtures/$fixture/source/book.epub")
        assertTrue("epub missing: ${epub.path}", epub.isFile)
        return epub
    }

    private fun parityWords(fixture: String): Int {
        val parity = File(repoRoot(), "spec/fixtures/ingest-parity/$fixture.json")
        assertTrue("parity missing: ${parity.path}", parity.isFile)
        val root = Json.parseToJsonElement(parity.readText(Charsets.UTF_8)).jsonObject
        return root["chapters"]!!.jsonArray.sumOf { chapter ->
            chapter.jsonObject["words"]!!.jsonPrimitive.int
        }
    }

    private fun writeZip(target: File, entries: Map<String, ByteArray>) {
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun containerXml(opfPath: String): ByteArray {
        return (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\">" +
                "<rootfiles><rootfile full-path=\"$opfPath\" " +
                "media-type=\"application/oebps-package+xml\"/></rootfiles></container>"
            ).toByteArray(Charsets.UTF_8)
    }

    /** Two-chapter EPUB; [firstHeading] may be empty to pin the drop wording. */
    private fun twoChapterEpub(target: File, firstHeading: String, wordsPerChapter: Int = 250) {
        fun chapterDoc(heading: String, seed: String): ByteArray {
            val words = (1..wordsPerChapter).joinToString(" ") { "$seed$it" }
            return (
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                    "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>t</title></head>" +
                    "<body><h1>$heading</h1><p>$words.</p>" +
                    "<p>\"We should leave,\" she said.</p></body></html>"
                ).toByteArray(Charsets.UTF_8)
        }
        val opf = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"id\" version=\"2.0\">" +
                "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" +
                "<dc:title>Synthetic Book</dc:title><dc:creator>Test Author</dc:creator>" +
                "<dc:language>en</dc:language>" +
                "<dc:identifier id=\"id\">test-id</dc:identifier></metadata>" +
                "<manifest>" +
                "<item id=\"ch1\" href=\"ch1.xhtml\" media-type=\"application/xhtml+xml\"/>" +
                "<item id=\"ch2\" href=\"ch2.xhtml\" media-type=\"application/xhtml+xml\"/>" +
                "<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>" +
                "</manifest>" +
                "<spine toc=\"ncx\"><itemref idref=\"ch1\"/><itemref idref=\"ch2\"/></spine></package>"
            ).toByteArray(Charsets.UTF_8)
        val ncx = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\">" +
                "<head><meta name=\"dtb:uid\" content=\"test-id\"/></head>" +
                "<docTitle><text>Synthetic Book</text></docTitle><navMap>" +
                "<navPoint id=\"np1\"><navLabel><text>First</text></navLabel>" +
                "<content src=\"ch1.xhtml\"/></navPoint>" +
                "<navPoint id=\"np2\"><navLabel><text>Second</text></navLabel>" +
                "<content src=\"ch2.xhtml\"/></navPoint>" +
                "</navMap></ncx>"
            ).toByteArray(Charsets.UTF_8)
        writeZip(
            target,
            mapOf(
                "META-INF/container.xml" to containerXml("EPUB/content.opf"),
                "EPUB/content.opf" to opf,
                "EPUB/toc.ncx" to ncx,
                "EPUB/ch1.xhtml" to chapterDoc(firstHeading, "alpha"),
                "EPUB/ch2.xhtml" to chapterDoc("Second Heading", "beta")
            )
        )
    }

    private fun runImport(
        epub: File,
        storage: MemStorage = MemStorage(),
        library: MemLibrary = MemLibrary(),
        clock: () -> Long = System::currentTimeMillis,
        onProgress: suspend (ImportProgress) -> Unit = {},
        onPrepareProgress: suspend (ImportProgress) -> Unit = {}
    ): Pair<IngestOutcome, Pair<MemStorage, MemLibrary>> = runBlocking {
        val outcome = IngestPipeline.importEpub(
            epubFile = epub,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
            storage = storage,
            library = library,
            clock = clock,
            onProgress = onProgress,
            onPrepareProgress = onPrepareProgress
        )
        Pair(outcome, Pair(storage, library))
    }

    // End to end on a real golden EPUB, round-tripped through IN1.

    @Test
    fun scribeGolden_importsAndRoundTripsThroughValidatorAndLoader() {
        val epub = fixtureEpub("scribe-golden")
        val (outcome, pair) = runImport(epub)
        val (storage, library) = pair
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        val report = imported.report

        assertEquals(2, report.chapters)
        assertEquals(parityWords("scribe-golden"), report.words)
        assertTrue("title non-blank, got: ${report.title}", report.title.isNotBlank())

        val sha = EpubContainerReader.sha256Hex(epub)
        assertEquals(DeviceBookIds.idForSha256(sha), report.bookId)

        val manifestRaw = storage.files[report.bundleDir + "/manifest.json"]?.toString(Charsets.UTF_8)
            ?: failNow("manifest missing in storage")
        assertTrue("manifest must be spec 2.0", "\"spec_version\": \"2.0\"" in manifestRaw)
        assertTrue("manifest must be unrendered", "\"render_state\": \"none\"" in manifestRaw)
        assertTrue("unrendered manifest carries no audio", "\"audio\"" !in manifestRaw)
        assertTrue("unrendered manifest carries no durations", "duration_ms" !in manifestRaw)

        val manifest = BundleParser.parseText(manifestRaw).getOrThrow()
        assertEquals(null, manifest.audio)
        assertEquals("none", manifest.renderState)
        assertTrue("voices needs narrator", manifest.voices.containsKey("narrator"))
        assertTrue("voices needs dialogue", manifest.voices.containsKey("dialogue"))
        assertEquals(report.bookId, manifest.id)

        val problems = BundleValidator.validate(
            report.bundleDir, manifest, storage::exists, storage::readText
        )
        assertTrue("written book must validate, got: $problems", problems.isEmpty())

        for (entry in manifest.chapters) {
            val raw = storage.readText(report.bundleDir + "/" + entry.text)
            assertTrue("no timings in ${entry.text}", "start_ms" !in raw)
            assertTrue("no durations in ${entry.text}", "duration_ms" !in raw)
            val parsed = ChapterTextLoader.parse(entry.text, raw).getOrThrow()
            assertEquals("2.0", parsed.specVersion)
            assertEquals(null, parsed.durationMs)
            for (sentence in parsed.sentencesInOrder()) {
                assertTrue(
                    "sid ${sentence.sid} speaker must be reserved, got ${sentence.speaker}",
                    sentence.speaker == "narrator" || sentence.speaker == "dialogue"
                )
            }
            val sids = parsed.sentencesInOrder().map { it.sid }
            assertEquals((1..sids.size).toList(), sids)
        }

        val row = library.books[report.bookId] ?: failNow("library row missing")
        assertEquals(report.bundleDir, row.bundlePath)
        assertEquals(0L, row.durationMs)

        val sourceBytes = storage.files[report.bundleDir + "/source/book.epub"]
            ?: failNow("source copy missing")
        assertEquals(sha, shaHex(sourceBytes))
    }

    @Test
    fun epub2Minimal_importsTwoChapters() {
        val (outcome, _) = runImport(fixtureEpub("epub2-minimal"))
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        assertEquals(2, imported.report.chapters)
        assertEquals(parityWords("epub2-minimal"), imported.report.words)
    }

    // Duplicate fast reject.

    @Test
    fun duplicateImport_detectedBeforeWork() {
        val epub = fixtureEpub("multivoice-golden")
        val storage = MemStorage()
        val library = MemLibrary()
        val first = runImport(epub, storage, library).first
        val firstId = (first as? IngestOutcome.Imported ?: failNow("want Imported, got $first"))
            .report.bookId

        var reads = 0
        val second = runBlocking {
            IngestPipeline.importEpub(
                epubFile = epub,
                booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
                storage = storage,
                library = library,
                readBook = { file, _ ->
                    reads++
                    EpubContainerReader.read(file)
                }
            )
        }
        val duplicate = second as? IngestOutcome.Duplicate
            ?: failNow("want Duplicate, got $second")
        assertEquals(firstId, duplicate.bookId)
        assertEquals(0, reads)
        assertEquals(1, library.books.size)
    }

    // Cancellation leaves nothing behind.

    @Test
    fun cancelMidImport_leavesNoFolderNoRowNoTemp() {
        val epub = temp.newFile("cancel.epub")
        twoChapterEpub(epub, "First Heading")
        val storage = MemStorage()
        val library = MemLibrary()
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"

        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var result: Result<IngestOutcome>? = null
            val job = launch {
                result = runCatching {
                    IngestPipeline.importEpub(
                        epubFile = epub,
                        booksRoot = root,
                        storage = storage,
                        library = library,
                        onProgress = {
                            entered.complete(Unit)
                            release.await()
                        }
                    )
                }
            }
            entered.await()
            job.cancel()
            job.join()
            assertTrue(
                "importEpub must throw CancellationException, got: $result",
                result?.exceptionOrNull() is kotlinx.coroutines.CancellationException
            )
        }

        assertTrue(
            "no bundle residue, got: ${storage.keysUnder(root)}",
            storage.keysUnder(root).isEmpty()
        )
        assertTrue("no library row, got: ${library.books}", library.books.isEmpty())
    }

    @Test
    fun cancelAfterRowUpsert_stillDeletesTheRow() {
        val epub = temp.newFile("cancel2.epub")
        twoChapterEpub(epub, "First Heading")
        val storage = MemStorage()
        val library = MemLibrary().also { it.deleteChecksCancellation = true }
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job = launch {
                var writes = 0
                IngestPipeline.importEpub(
                    epubFile = epub,
                    booksRoot = root,
                    storage = storage,
                    library = library,
                    onProgress = {
                        // The second write event comes after the early row upsert.
                        if (++writes == 2) {
                            entered.complete(Unit)
                            release.await()
                        }
                    }
                )
            }
            entered.await()
            assertTrue("row must exist before cancel", library.books.isNotEmpty())
            job.cancel()
            job.join()
        }
        assertTrue("ghost row left: ${library.books}", library.books.isEmpty())
        assertTrue(storage.keysUnder(root).isEmpty())
    }

    // Same-book serialization (IN8): two concurrent imports of one book
    // end as one Imported plus one Duplicate, never a rename Failed.

    @Test
    fun concurrentSameBookImports_serializeToImportedPlusDuplicate() {
        val epub = temp.newFile("race.epub")
        twoChapterEpub(epub, "First Heading")
        val storage = MemStorage()
        val library = MemLibrary()
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"

        runBlocking {
            val first = async {
                IngestPipeline.importEpub(
                    epubFile = epub,
                    booksRoot = root,
                    storage = storage,
                    library = library,
                    onProgress = { delay(200) }
                )
            }
            // The second import starts while the first is mid-write, so
            // without the per-hash lock its duplicate scan would miss and
            // the rename would collide.
            delay(50)
            val second = async {
                IngestPipeline.importEpub(
                    epubFile = epub,
                    booksRoot = root,
                    storage = storage,
                    library = library
                )
            }
            val outcomes = awaitAll(first, second)
            val imported = outcomes.filterIsInstance<IngestOutcome.Imported>()
            val duplicates = outcomes.filterIsInstance<IngestOutcome.Duplicate>()
            assertEquals("one import must win, got: $outcomes", 1, imported.size)
            assertEquals("loser must be Duplicate, got: $outcomes", 1, duplicates.size)
            assertEquals(
                imported.single().report.bookId,
                duplicates.single().bookId
            )
        }

        assertEquals(1, library.books.size)
        assertTrue(
            "no temp residue, got: ${storage.keysUnder(root)}",
            storage.keysUnder(root).none { "/.tmp-" in it }
        )
    }

    // Failure shapes: file plus rule.

    @Test
    fun corruptEpub_failsNamingFileAndRule() {
        val epub = temp.newFile("corrupt.epub")
        epub.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        val (outcome, pair) = runImport(epub)
        val failed = outcome as? IngestOutcome.Failed ?: failNow("want Failed, got $outcome")
        assertEquals(1, failed.errors.size)
        assertTrue("error names the file, got: ${failed.errors}", "corrupt.epub" in failed.errors.single())
        assertTrue("no residue, got: ${pair.first.files}", pair.first.files.isEmpty())
        assertTrue(pair.second.books.isEmpty())
    }

    @Test
    fun missingEpub_failsNamingFile() {
        val epub = File(temp.root, "absent.epub")
        val outcome = runImport(epub).first
        val failed = outcome as? IngestOutcome.Failed ?: failNow("want Failed, got $outcome")
        assertTrue("error names the file, got: ${failed.errors}", "absent.epub" in failed.errors.single())
    }

    @Test
    fun nonLinearOnlySpine_failsWithNoReadableChapters() {
        val target = temp.newFile("nonlinear.epub")
        val opf = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"id\" version=\"2.0\">" +
                "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" +
                "<dc:title>Cover Only</dc:title><dc:language>en</dc:language>" +
                "<dc:identifier id=\"id\">test-id</dc:identifier></metadata>" +
                "<manifest>" +
                "<item id=\"cover\" href=\"cover.xhtml\" media-type=\"application/xhtml+xml\"/>" +
                "</manifest>" +
                "<spine><itemref idref=\"cover\" linear=\"no\"/></spine></package>"
            ).toByteArray(Charsets.UTF_8)
        val cover = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>c</title></head>" +
                "<body><p>Cover page.</p></body></html>"
            ).toByteArray(Charsets.UTF_8)
        writeZip(
            target,
            mapOf(
                "META-INF/container.xml" to containerXml("EPUB/content.opf"),
                "EPUB/content.opf" to opf,
                "EPUB/cover.xhtml" to cover
            )
        )
        val outcome = runImport(target).first
        val failed = outcome as? IngestOutcome.Failed ?: failNow("want Failed, got $outcome")
        assertTrue("rule named, got: ${failed.errors}", "no readable chapters" in failed.errors.single())
    }

    // Drop wording follows the rules doc, not Scribe.

    @Test
    fun emptyHeading_dropsWithRulesDocWording() {
        val epub = temp.newFile("drops.epub")
        twoChapterEpub(epub, "")
        val (outcome, _) = runImport(epub)
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        assertEquals(2, imported.report.chapters)
        assertTrue(
            "rules-doc drop wording, got: ${imported.report.drops}",
            imported.report.drops.any { "dropped empty heading" in it }
        )
    }

    // Progress plus fakeable clock.

    @Test
    fun progressEvents_firePerChapterInOrder() {
        val epub = temp.newFile("progress.epub")
        twoChapterEpub(epub, "First Heading")
        val events = ArrayList<ImportProgress>()
        val (outcome, _) = runImport(epub, onProgress = { events.add(it) })
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        assertEquals(2, events.size)
        assertEquals(listOf(1, 2), events.map { it.chaptersDone })
        assertEquals(listOf(1, 2), events.map { it.chapterIndex })
        assertTrue(events.all { it.totalChapters == 2 })
        assertEquals(
            listOf("First", "Second"),
            events.map { it.chapterTitle }
        )
    }

    @Test
    fun prepareProgress_coversSplitAndValidatePhases() {
        val epub = temp.newFile("progress-phases.epub")
        twoChapterEpub(epub, "First Heading")
        val writes = ArrayList<ImportProgress>()
        val prepared = ArrayList<ImportProgress>()
        val (outcome, _) = runImport(
            epub,
            onProgress = { writes.add(it) },
            onPrepareProgress = { prepared.add(it) }
        )
        if (outcome !is IngestOutcome.Imported) failNow("want Imported, got $outcome")
        // Structure steps come first (see structurePass test); then the split
        // pass (2 chapters) plus self-check pass (2 chapters).
        val chapters = prepared.filter { it.phase != ImportPhase.Structure }
        assertEquals(4, chapters.size)
        assertEquals(listOf(1, 2, 1, 2), chapters.map { it.chapterIndex })
        assertEquals(listOf(1, 2, 1, 2), chapters.map { it.chaptersDone })
        assertTrue(chapters.all { it.totalChapters == 2 })
        assertEquals(2, writes.size)
        // The counter restarts per pass, so each event names its pass.
        assertEquals(
            listOf(ImportPhase.Preparing, ImportPhase.Preparing, ImportPhase.Checking, ImportPhase.Checking),
            chapters.map { it.phase }
        )
        assertTrue(writes.all { it.phase == ImportPhase.Saving })
    }

    @Test
    fun structurePass_reportsBeforeAnyChapterWork() {
        val epub = temp.newFile("progress-structure.epub")
        twoChapterEpub(epub, "First Heading")
        val prepared = ArrayList<ImportProgress>()
        val (outcome, _) = runImport(epub, onPrepareProgress = { prepared.add(it) })
        if (outcome !is IngestOutcome.Imported) failNow("want Imported, got $outcome")
        val s = ImportPhase.Structure
        // The step is announced first, then once per spine document (before it is read), then done;
        // only after that does any per-chapter pass start.
        assertEquals(
            listOf(
                ImportProgress(0, 0, 0, "", s),
                ImportProgress(0, 0, 2, "", s),
                ImportProgress(1, 1, 2, "", s),
                ImportProgress(2, 2, 2, "", s),
                ImportProgress(1, 1, 2, "First", ImportPhase.Preparing),
                ImportProgress(2, 2, 2, "Second", ImportPhase.Preparing),
                ImportProgress(1, 1, 2, "First", ImportPhase.Checking),
                ImportProgress(2, 2, 2, "Second", ImportPhase.Checking)
            ),
            prepared
        )
    }

    @Test
    fun cancelDuringStructurePass_leavesNoFolderNoRowNoTemp() {
        val epub = temp.newFile("cancel-structure.epub")
        twoChapterEpub(epub, "First Heading")
        val storage = MemStorage()
        val library = MemLibrary()
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            var result: Result<IngestOutcome>? = null
            val job = launch {
                result = runCatching {
                    IngestPipeline.importEpub(
                        epubFile = epub,
                        booksRoot = root,
                        storage = storage,
                        library = library,
                        onPrepareProgress = {
                            if (it.phase == ImportPhase.Structure && it.chaptersDone == 1) {
                                entered.complete(Unit)
                                CompletableDeferred<Unit>().await()
                            }
                        }
                    )
                }
            }
            entered.await()
            job.cancel()
            job.join()
            assertTrue(
                "importEpub must throw CancellationException, got: $result",
                result?.exceptionOrNull() is kotlinx.coroutines.CancellationException
            )
        }
        assertTrue("no residue, got: ${storage.keysUnder(root)}", storage.keysUnder(root).isEmpty())
        assertTrue("no library row, got: ${library.books}", library.books.isEmpty())
    }

    @Test
    fun structurePass_readsEachSpineDocumentOnce() {
        val epub = temp.newFile("progress-reads.epub")
        twoChapterEpub(epub, "First Heading")
        val reads = ArrayList<String>()
        val outcome = runBlocking {
            SpineReader(epub).use { spines ->
                IngestPipeline.importEpub(
                    epubFile = epub,
                    booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
                    storage = MemStorage(),
                    library = MemLibrary(),
                    readSpine = { _, entry ->
                        reads.add(entry)
                        spines.read(entry)
                    }
                )
            }
        }
        if (outcome !is IngestOutcome.Imported) failNow("want Imported, got $outcome")
        assertEquals(listOf("EPUB/ch1.xhtml", "EPUB/ch2.xhtml"), reads)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun importedBook_readsFirstChapterText() = runTest {
        val epub = temp.newFile("read.epub")
        twoChapterEpub(epub, "First Heading")
        val storage = MemStorage()
        val library = MemLibrary()
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"
        val outcome = IngestPipeline.importEpub(
            epubFile = epub,
            booksRoot = root,
            storage = storage,
            library = library
        )
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        // Open path in production order: manifest, text paths, one chapter.
        val manifestRaw = storage.readText(imported.report.bundleDir + "/manifest.json")
        val manifest = BundleParser.parseText(manifestRaw).getOrThrow()
        val textPaths = manifest.chapters.sortedBy { it.index }
            .map { "${imported.report.bundleDir}/${it.text}" }
        val progress = object : ProgressRepository {
            override suspend fun save(
                bookId: String,
                chapterIndex: Int,
                positionMs: Long,
                sentenceSid: Int?
            ): Result<Unit> = Result.success(Unit)
            override suspend fun load(bookId: String): Result<ProgressEntity?> =
                Result.success(null)
            override fun observeAll() = kotlinx.coroutines.flow.flowOf<Map<String, ProgressEntity>>(emptyMap())
            override suspend fun delete(bookId: String): Result<Unit> =
                Result.success(Unit)
        }
        val vm = UnrenderedReaderViewModel(
            bookId = imported.report.bookId,
            storage = storage,
            textPathForChapter = { textPaths.getOrNull(it) },
            chapterCount = textPaths.size,
            progress = progress,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        try {
            vm.state.test {
                // The chapter load hops through Dispatchers.IO (real
                // threads, like production), so wait for it instead of
                // trusting the virtual clock past the hop.
                var state = awaitItem()
                while (state.chapter == null && state.textError == null) {
                    state = awaitItem()
                }
                assertNull("load error: ${state.textError}", state.textError)
                val chapter = state.chapter ?: failNow("chapter 1 text must load")
                val sentences = chapter.sentencesInOrder()
                assertTrue(sentences.isNotEmpty())
                assertTrue(sentences.first().text.isNotBlank())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            vm.clear()
        }
    }

    @Test
    fun epubPublishesBeforePreparingChapterTwoAndRestartsAfterInterruptedImport() {
        val epub = fixtureEpub("scribe-golden")
        val storage = MemStorage()
        val library = MemLibrary()
        val interrupted = MemStorage()
        val prepared = mutableListOf<Int>()
        library.afterStore = {
            assertEquals(listOf(1), prepared)
            interrupted.files.putAll(storage.files)
        }
        val (outcome, _) = runImport(
            epub, storage, library, clock = { 1000L },
            onPrepareProgress = {
                if (it.phase == ImportPhase.Preparing) prepared.add(it.chapterIndex)
            }
        )
        val report = (outcome as IngestOutcome.Imported).report
        assertEquals(listOf(1, 2), prepared)
        val dir = report.bundleDir
        assertTrue(interrupted.exists("$dir/text/ch001.json"))
        assertTrue(!interrupted.exists("$dir/text/ch002.json"))
        assertEquals(listOf(dir), StaleImportSweep.sweep(dir.substringBeforeLast('/'), interrupted))
        val (retry, _) = runImport(epub, interrupted, library.apply { afterStore = null }, clock = { 1000L })
        assertEquals(outcome, retry)
        assertEquals(storage.files.keys, interrupted.files.keys)
        for ((path, bytes) in storage.files) {
            assertTrue(path, bytes.contentEquals(interrupted.files.getValue(path)))
        }
    }

    @Test
    fun pdfCancelDuringLaterPreparationRemovesPublishedBookAndAllowsRetry() = runBlocking {
        val pdf = temp.newFile("partial.pdf").apply { writeText("fixture") }
        val pages = List(41) { "Page ${it + 1}. \"Ready?\" she asked." }
        val storage = MemStorage()
        val library = MemLibrary()
        val prepared = mutableListOf<Int>()
        library.afterStore = { assertEquals(listOf(1), prepared) }
        try {
            IngestPipeline.importPdf(
                pdf, temp.root.absolutePath.replace('\\', '/') + "/Auloud", storage, library,
                openBook = { FakePdfBook(pages) },
                onPrepareProgress = {
                    if (it.phase == ImportPhase.Preparing) {
                        prepared.add(it.chapterIndex)
                        if (it.chapterIndex == 2) {
                            val dir = library.books.values.single().bundlePath
                            assertTrue(storage.exists("$dir/text/ch001.json"))
                            assertTrue(!storage.exists("$dir/text/ch002.json"))
                            throw kotlinx.coroutines.CancellationException("cancel during preparation")
                        }
                    }
                }
            )
            failNow("expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertEquals(listOf(1, 2), prepared)
        }
        assertTrue(storage.files.isEmpty())
        assertTrue(library.books.isEmpty())
        library.afterStore = null
        val (retry, _) = runPdfImport(pdf, FakePdfBook(pages), storage, library)
        assertEquals(3, (retry as IngestOutcome.Imported).report.chapters)
    }

    @Test
    fun stagedImport_opensAfterFirstChapter() {
        // Gated second-chapter write: the book must open (row, manifest,
        // chapter one, marker) while the rest still streams behind.
        val epub = temp.newFile("staged.epub")
        twoChapterEpub(epub, "First Heading")
        val inner = MemStorage()
        val gate = java.util.concurrent.atomic.AtomicBoolean(false)
        val storage = object : BundleStorage by inner {
            override fun writeText(path: String, text: String) {
                if (path.endsWith("ch002.json")) {
                    while (!gate.get()) Thread.sleep(5)
                }
                inner.writeText(path, text)
            }
        }
        val library = MemLibrary()
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"
        var outcome: IngestOutcome? = null
        runBlocking {
            val job = launch(Dispatchers.Default) {
                outcome = IngestPipeline.importEpub(
                    epubFile = epub,
                    booksRoot = root,
                    storage = storage,
                    library = library
                )
            }
            val dir = waitUntil(15_000L) {
                library.books.values.singleOrNull()?.bundlePath
            } ?: throw AssertionError("library row must land before chapter two")
            awaitTrue(15_000L) { storage.exists("$dir/text/ch001.json") }
            assertTrue("marker present mid-flight", storage.exists("$dir/.importing"))
            assertTrue(
                "chapter two still streaming",
                !storage.exists("$dir/text/ch002.json")
            )
            val manifest = BundleParser.parseText(
                storage.readText("$dir/manifest.json")
            ).getOrThrow()
            assertEquals(2, manifest.chapters.size)
            gate.set(true)
            withTimeout(30_000L) { job.join() }
            if (outcome !is IngestOutcome.Imported) {
                throw AssertionError("want Imported, got $outcome")
            }
            assertTrue(
                "marker cleared at the end",
                !storage.exists("$dir/.importing")
            )
            assertTrue(storage.exists("$dir/text/ch002.json"))
        }
    }

    private fun <T> waitUntil(timeoutMs: Long, cond: () -> T?): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val value = cond()
            if (value != null) return value
            if (System.currentTimeMillis() > deadline) return null
            Thread.sleep(20)
        }
    }

    private fun awaitTrue(timeoutMs: Long, cond: () -> Boolean) {
        if (waitUntil(timeoutMs) { if (cond()) Unit else null } == null) {
            throw AssertionError("timed out waiting for import state")
        }
    }

    // PDF1: on-device PDF import over a fake PdfBook (the PdfBox adapter
    // needs a real Android context, so the JVM suite never touches it).

    private suspend fun runPdfImport(
        pdf: File,
        book: PdfBook,
        storage: MemStorage = MemStorage(),
        library: MemLibrary = MemLibrary()
    ): Pair<IngestOutcome, Pair<MemStorage, MemLibrary>> {
        val outcome = IngestPipeline.importPdf(
            pdfFile = pdf,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
            storage = storage,
            library = library,
            openBook = { book }
        )
        return outcome to (storage to library)
    }

    @Test
    fun pdfDuplicateRequiresDeviceIdentityAndUnchangedBytes() = runBlocking {
        val pdf = File(temp.root, "harbor.pdf").apply { writeText("%PDF-1 Harbor") }
        val storage = MemStorage()
        val library = MemLibrary()
        suspend fun pick() = runPdfImport(
            pdf, FakePdfBook(listOf("A ship arrived in the harbor.")), storage, library
        ).first
        val first = (pick() as IngestOutcome.Imported).report
        assertEquals(first.bookId, (pick() as IngestOutcome.Duplicate).bookId)
        assertEquals(1, library.books.size)

        // A new library contains only two non-device manifests for these bytes.
        val other = MemStorage()
        val manifest = storage.readText(first.bundleDir + "/manifest.json")
        val root = first.bundleDir.substringBeforeLast('/')
        for (name in listOf("scribe", "range")) {
            val id = java.util.UUID.nameUUIDFromBytes(name.toByteArray()).toString()
            val raw = manifest.replace(first.bookId, id)
            assertEquals(id, BundleParser.parseText(raw).getOrThrow().id)
            other.writeBytes("$root/$name/manifest.json", raw.toByteArray())
        }
        val imported = runPdfImport(pdf, FakePdfBook(listOf("A ship arrived in the harbor.")), other).first
        assertEquals(first.bookId, (imported as IngestOutcome.Imported).report.bookId)
        assertEquals(3, other.listBundleDirs(root).size)

        pdf.writeText("%PDF-2 Changed harbor")
        val changed = (pick() as IngestOutcome.Imported).report
        assertTrue(changed.bookId != first.bookId)
        assertEquals(2, library.books.size)
        assertEquals(changed.bookId, (pick() as IngestOutcome.Duplicate).bookId)
    }

    @Test
    fun pdfImport_writesPdfBundleAndRoundTrips() = runBlocking {
        val pdf = File(temp.root, "tiny.pdf")
        pdf.writeBytes(byteArrayOf(37, 80, 68, 70, 45))
        val (outcome, pair) = runPdfImport(
            pdf,
            FakePdfBook(listOf("First page words.\n\nSecond para.", "Third page words."))
        )
        val (storage, library) = pair
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        val report = imported.report
        assertEquals(1, report.chapters)
        assertEquals("Tiny PDF", report.title)

        val manifestRaw = storage.files[report.bundleDir + "/manifest.json"]?.toString(Charsets.UTF_8)
            ?: failNow("manifest missing in storage")
        assertTrue("manifest must be pdf type", "\"type\": \"pdf\"" in manifestRaw)
        assertTrue(
            "manifest must point at the pdf source",
            "\"file\": \"source/book.pdf\"" in manifestRaw
        )

        val manifest = BundleParser.parseText(manifestRaw).getOrThrow()
        assertEquals("pdf", manifest.type)
        val problems = BundleValidator.validate(
            report.bundleDir, manifest, storage::exists, storage::readText
        )
        assertTrue("written book must validate, got: $problems", problems.isEmpty())

        val sourceBytes = storage.files[report.bundleDir + "/source/book.pdf"]
            ?: failNow("source copy missing")
        assertEquals(shaHex(pdf.readBytes()), shaHex(sourceBytes))

        val row = library.books[report.bookId] ?: failNow("library row missing")
        assertEquals(report.bundleDir, row.bundlePath)
    }

    @Test
    fun importedPdfFeedsLiveSpeechAndAudiobookRendering() = runBlocking {
        val pdf = temp.newFile("speech.pdf").apply { writeText("%PDF") }
        val expected = listOf("She walked home.", "He opened the door.")
        val (outcome, pair) = runPdfImport(pdf, FakePdfBook(expected))
        val storage = pair.first
        val dir = (outcome as IngestOutcome.Imported).report.bundleDir
        val manifest = BundleParser.parseFrom(storage, "$dir/manifest.json").getOrThrow()
        val store = MemRenderVoiceStore("system:offline", "system:offline")
        val driver = mockk<StreamTtsDriver> {
            every { isReady } returns true
            every { offlineVoiceNames() } returns setOf("offline")
            every { defaultVoiceName() } returns "offline"
        }
        mockkStatic(Log::class)
        try {
            every { Log.d(any(), any()) } returns 0
            val builder = StreamChapterBuilder(storage, { store }, { driver })
            val input = (builder.build(dir, manifest, chapterPos = 0, startSid = null) as StreamBuildResult.Ready).built.input
            val live = StreamCore(input.sentences, input.volumes, input.pausesAfterSid)
                .start(input.startSid).filterIsInstance<SpeakUtterance>()
            assertEquals(expected, live.map { it.text })
        } finally {
            unmockkStatic(Log::class)
        }

        val chapter = ChapterTextLoader.load(storage, "$dir/${manifest.chapters.single().text}").getOrThrow()
        assertEquals(listOf(1, 2), chapter.sentencesInOrder().map { it.page })
        val engine = ScriptedSpoolEngine("system", listOf("system:offline"))
        val voices = RenderVoices.resolve(EngineRegistry(listOf(engine)), store) { "test-1" }.getOrThrow()
        val rendered = SpoolRenderer.renderChapter(0, 1, chapter, voices, "spool", MemSpoolIo())
        assertTrue(rendered is ChapterSpoolOutcome.Completed)
        assertEquals(expected, engine.calls.map { it.text })
    }

    @Test
    fun pdfImport_pageReadFailureFailsInsteadOfThrowing() = runBlocking {
        val pdf = File(temp.root, "bad.pdf")
        pdf.writeBytes(byteArrayOf(37, 80, 68, 70, 45))
        val throwing = object : PdfBook {
            override val pageCount = 2
            override val title: String? = null
            override val author: String? = null
            override fun pageText(page: Int): String = throw IOException("bad stream")
            override fun close() {}
        }
        val (outcome, _) = runPdfImport(pdf, throwing)
        val failed = outcome as? IngestOutcome.Failed ?: failNow("want Failed, got $outcome")
        assertTrue(failed.errors.single(), "bad.pdf" in failed.errors.single())
        val oom = object : PdfBook by throwing {
            override fun pageText(page: Int): String = throw OutOfMemoryError("pdf")
        }
        val (outcome2, _) = runPdfImport(pdf, oom)
        assertTrue("want Failed, got $outcome2", outcome2 is IngestOutcome.Failed)
    }

    @Test
    fun pdfImport_usesDisplayNameForTitleAndErrors() = runBlocking {
        val pdf = File(temp.root, "import-1732.pdf")
        pdf.writeBytes(byteArrayOf(37, 80, 68, 70, 45))
        val ok = IngestPipeline.importPdf(
            pdfFile = pdf,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
            storage = MemStorage(),
            library = MemLibrary(),
            displayName = "My Novel.pdf",
            openBook = { FakePdfBook(listOf("Some words here."), title = null) }
        )
        assertEquals("My Novel", (ok as IngestOutcome.Imported).report.title)
        val bad = IngestPipeline.importPdf(
            pdfFile = pdf,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud2",
            storage = MemStorage(),
            library = MemLibrary(),
            displayName = "My Novel.pdf",
            openBook = { FakePdfBook(listOf("", "")) }
        )
        val msg = (bad as IngestOutcome.Failed).errors.single()
        assertTrue(msg, "My Novel.pdf" in msg && "import-1732" !in msg)
    }

    @Test
    fun pdfImport_openOutOfMemoryFailsInsteadOfThrowing() = runBlocking {
        val pdf = File(temp.root, "huge.pdf")
        pdf.writeBytes(byteArrayOf(37, 80, 68, 70, 45))
        val outcome = IngestPipeline.importPdf(
            pdfFile = pdf,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
            storage = MemStorage(),
            library = MemLibrary(),
            displayName = "huge.pdf",
            openBook = { throw OutOfMemoryError("pdf") }
        )
        val msg = (outcome as IngestOutcome.Failed).errors.single()
        assertTrue(msg, "huge.pdf" in msg && "out of memory" in msg)
    }

    @Test
    fun pdfImport_fallbackTitleKeepsADotThatIsNotAnExtension() = runBlocking {
        val pdf = File(temp.root, "import-9.pdf")
        pdf.writeBytes(byteArrayOf(37, 80, 68, 70, 45))
        val ok = IngestPipeline.importPdf(
            pdfFile = pdf,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
            storage = MemStorage(),
            library = MemLibrary(),
            displayName = "Vol. 2",
            openBook = { FakePdfBook(listOf("Some words here."), title = null) }
        )
        assertEquals("Vol. 2", (ok as IngestOutcome.Imported).report.title)
    }

    @Test
    fun epubImport_readFailureNamesThePickedFileNotTheScratchFile() = runBlocking {
        val scratch = File(temp.root, "import-1732.epub")
        scratch.writeText("this is not a zip")
        val outcome = IngestPipeline.importEpub(
            epubFile = scratch,
            booksRoot = temp.root.absolutePath.replace('\\', '/') + "/Auloud",
            storage = MemStorage(),
            library = MemLibrary(),
            displayName = "My Novel.epub"
        )
        val msg = (outcome as IngestOutcome.Failed).errors.single()
        assertTrue(msg, "My Novel.epub" in msg && "import-1732" !in msg)
    }

    @Test
    fun cancelMidUpsert_stillDeletesTheRow() {
        val epub = temp.newFile("cancel3.epub")
        twoChapterEpub(epub, "First Heading")
        val storage = MemStorage()
        val library = MemLibrary().also { it.deleteChecksCancellation = true }
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            library.afterStore = {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            val job = launch {
                IngestPipeline.importEpub(epubFile = epub, booksRoot = root, storage = storage, library = library)
            }
            entered.await()
            job.cancel()
            job.join()
        }
        assertTrue("ghost row left: ${library.books}", library.books.isEmpty())
        assertTrue(storage.keysUnder(root).isEmpty())
    }

    @Test
    fun import_waitsForAnyHolderOfTheBundleIdLock() {
        val epub = temp.newFile("locked.epub")
        twoChapterEpub(epub, "First Heading")
        val library = MemLibrary()
        val root = temp.root.absolutePath.replace('\\', '/') + "/Auloud"
        val bookId = DeviceBookIds.idForSha256(EpubContainerReader.sha256Hex(epub))
        runBlocking {
            val release = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.Default) {
                ImportLocks.withBookLock(bookId) { held.complete(Unit); release.await() }
            }
            held.await()
            val job = launch(Dispatchers.Default) {
                IngestPipeline.importEpub(epubFile = epub, booksRoot = root, storage = MemStorage(), library = library)
            }
            kotlinx.coroutines.delay(300)
            assertTrue("import must wait for the bundle-id lock", library.books.isEmpty() && job.isActive)
            release.complete(Unit)
            withTimeout(30_000L) { job.join(); holder.join() }
            assertEquals(1, library.books.size)
        }
    }

    @Test
    fun pdfImport_emptyPagesFailNamingTheFile() = runBlocking {
        val pdf = File(temp.root, "blank.pdf")
        pdf.writeBytes(byteArrayOf(37, 80, 68, 70, 45))
        val (outcome, _) = runPdfImport(pdf, FakePdfBook(listOf("", "   ")))
        val failed = outcome as? IngestOutcome.Failed
            ?: failNow("want Failed, got $outcome")
        assertTrue("names the file, got: ${failed.errors}", "blank.pdf" in failed.errors.single())
    }

    @Test
    fun elapsedTime_comesFromInjectedClock() {
        val epub = fixtureEpub("multivoice-golden")
        var now = 5000L
        val (outcome, _) = runImport(
            epub,
            clock = { now },
            onProgress = { now = 6123L }
        )
        val imported = outcome as? IngestOutcome.Imported
            ?: failNow("want Imported, got $outcome")
        assertEquals(1123L, imported.report.elapsedMs)
    }

    private fun shaHex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /** JUnit's `fail` returns Unit (poisoning elvis types), so tests use this. */
    private fun failNow(message: String): Nothing = throw AssertionError(message)
}
