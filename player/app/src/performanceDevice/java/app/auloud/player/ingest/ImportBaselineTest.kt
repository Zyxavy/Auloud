package app.auloud.player.ingest

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock.elapsedRealtime
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.openPdfPages
import app.auloud.player.storage.renderPage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

class ImportBaselineTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    @Test
    fun importAndReopen() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val trials = args.getString("trials", "5").toInt()
        val count = args.getString("count", "20").toInt()
        require(trials > 0 && count > 0)
        val formats = if (args.getString("pdf1") == "true") listOf("reader") else listOf("epub", "pdf")
        for (format in formats) {
            for (trial in 1..trials) {
                val dir = File(context.cacheDir, "import-baseline-${UUID.randomUUID()}")
                check(dir.mkdir())
                try {
                    val source = if (format == "reader") BaselineBooks.readerPdf(dir, count)
                        else BaselineBooks.create(dir, format, count)
                    val database = Room.databaseBuilder(
                        context, AuloudDatabase::class.java, File(dir, "library.db").absolutePath
                    ).build()
                    val row = try {
                        measure(source, database, format, trial, count, File(dir, "books").absolutePath)
                    } finally {
                        database.close()
                    }
                    runner.sendStatus(0, Bundle().apply {
                        putString("performanceMeasurements", row.toString())
                    })
                } finally {
                    check(dir.deleteRecursively()) { "Could not remove $dir" }
                }
            }
        }
    }

    private suspend fun measure(
        source: File,
        database: AuloudDatabase,
        format: String,
        trial: Int,
        count: Int,
        root: String
    ): JSONObject = coroutineScope {
        val storage = FileBundleStorage()
        val repository = RoomLibraryRepository(database.bookDao(), storage)
        check(repository.books().first().isEmpty())
        var first = 0L
        val library = object : LibraryRepository by repository {
            override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> {
                // The first write callback still points at staging. Publication makes it readable.
                return repository.importBundle(bundleDir, manifest).onSuccess {
                    first = elapsedRealtime()
                    check(storage.exists("$bundleDir/${manifest.chapters.first().text}"))
                }
            }
        }

        val baseline = Debug.getPss()
        var peak = baseline
        var samples = 1
        fun sample() {
            peak = maxOf(peak, Debug.getPss())
            samples++
        }
        fun startSampler() = launch(Dispatchers.Default) {
            while (true) {
                delay(100)
                sample()
            }
        }
        val sampler = startSampler()
        val extracted = mutableSetOf<Int>()
        val start = elapsedRealtime()
        val outcome = if (format == "epub") {
            IngestPipeline.importEpub(source, root, storage, library)
        } else if (format == "reader") {
            IngestPipeline.importPdf(source, root, storage, library, appContext = context) { file ->
                val book = openPdfBook(file, context)
                object : PdfBook by book {
                    override fun pagesText(first: Int, last: Int): List<String> {
                        extracted.addAll(first..last)
                        return book.pagesText(first, last)
                    }
                }
            }
        } else {
            IngestPipeline.importPdf(source, root, storage, library, appContext = context)
        }
        val complete = elapsedRealtime()
        if (format != "reader") {
            sampler.cancelAndJoin()
            sample()
        }
        check(outcome is IngestOutcome.Imported) { "$format trial $trial failed: $outcome" }
        check(first in start..complete)
        val report = outcome.report
        val expected = if (format == "epub") count else 1 + (count - 1) / PdfStructure.PAGES_PER_CHAPTER
        check(report.chapters == expected) { "Expected $expected chapters, got ${report.chapters}" }

        suspend fun render(path: String) {
            openPdfPages(context, storage, "$path/${IngestWriter.SOURCE_PDF_REL}").use {
                check(it.pageCount == count)
                it.renderPage(0, 1200).recycle()
            }
        }
        var bitmap = 0L
        var importPeak = 0L
        var importSamples = 0
        if (format == "reader") {
            check(extracted == (1..count).toSet())
            render(checkNotNull(repository.book(report.bookId)).bundlePath)
            bitmap = elapsedRealtime()
            sampler.cancelAndJoin()
            sample()
            importPeak = peak
            importSamples = samples
            peak = Debug.getPss()
            samples = 1
        }
        val reopenSampler = if (format == "reader") startSampler() else null
        val reopen = elapsedRealtime()
        val path = checkNotNull(repository.book(report.bookId)).bundlePath
        val manifest = BundleParser.parseFrom(storage, "$path/manifest.json").getOrThrow()
        suspend fun sentences(index: Int) = ChapterTextLoader.load(
            storage, "$path/${manifest.chapters[index].text}"
        ).getOrThrow().sentencesInOrder()
        val opening = sentences(0)
        val ready = elapsedRealtime()
        val extra = JSONObject()
        if (format == "reader") {
            render(path)
            val rendered = elapsedRealtime()
            reopenSampler?.cancelAndJoin()
            sample()
            extra.put("import_bitmap_ms", bitmap - start)
                .put("reopen_bitmap_ms", rendered - reopen)
                .put("extracted_pages", extracted.size)
                .put("rendered_page", 1)
                .put("reopen_samples", samples)
                .put("reopen_pss_peak_kb", peak)
            peak = importPeak
            samples = importSamples
        }
        check(opening.isNotEmpty() && manifest.chapters.size == expected)
        if (format == "pdf") {
            val pages = opening.mapNotNullTo(mutableSetOf()) { it.page }
            for (index in 1 until expected) sentences(index).mapNotNullTo(pages) { it.page }
            check(pages == (1..count).toSet()) { "Expected $count pages, read ${pages.size}" }
        }

        extra
            .put("format", format)
            .put("trial", trial)
            .put("count", count)
            .put("chapters", report.chapters)
            .put("first_ms", first - start)
            .put("complete_ms", complete - start)
            .put("reopen_ms", ready - reopen)
            .put("pss_start_kb", baseline)
            .put("pss_peak_kb", peak)
            .put("samples", samples)
    }
}
