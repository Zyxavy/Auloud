package app.auloud.player.ingest

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LazyEpubTest {

    private lateinit var workDir: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        workDir = File(context.cacheDir, "lazy-epub-test-${UUID.randomUUID()}")
        check(workDir.mkdirs()) { "Could not create $workDir" }
    }

    @After
    fun tearDown() {
        if (::workDir.isInitialized && workDir.exists()) {
            check(workDir.deleteRecursively()) { "Could not remove $workDir" }
        }
    }

    @Test
    fun normalMultiChapter_readsOnlyTwoEntriesBeforeFirstAndMatchesEager() {
        val epub = BaselineBooks.create(workDir, "epub", 20)
        val (first, lazy, allReads) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf("OEBPS/ch001.xhtml", "OEBPS/ch002.xhtml")
        )
        assertNotNull(first)
        assertEquals(20, lazy.structure.chapters.size)
        assertEquals(20, allReads.size)

        var contractFirst: IngestChapter? = null
        val contractResult = runBlocking { lazyEpub(epub) { contractFirst = it } }
        assertEquals(first, contractFirst)
        assertEquals(lazy, contractResult)
    }

    @Test
    fun leadingDropsAndLeadingTinies_mergesIntoFirstBeforeEmitAndStopsEarly() {
        val toc = listOf(
            "tiny1.xhtml" to "Epigraph",
            "tiny2.xhtml" to "Prologue",
            "full1.xhtml" to "Opening Act",
            "full2.xhtml" to "Second Act",
            "full3.xhtml" to "Third Act",
            "full4.xhtml" to "Fourth Act"
        )
        val epub = writeEpub(
            name = "leading-drops-tinies.epub",
            specs = listOf(
                SpineSpec("nl", "nonlinear.xhtml", fullHtml("Hidden", 220, "nl"), linear = false),
                SpineSpec("nav", "nav.xhtml", navXhtml(toc), isNav = true),
                SpineSpec("img", "img.xhtml", "<html><body><div><img src=\"pic.jpg\" alt=\"pic\"/></div></body></html>"),
                SpineSpec("empty", "empty.xhtml", "<html><body><p>   </p></body></html>"),
                SpineSpec("boiler", "boiler.xhtml", "<html><body><p>Copyright 2026 Example Press. All rights reserved.</p></body></html>"),
                SpineSpec("tiny1", "tiny1.xhtml", tinyHtml("Epigraph", "A short epigraph.")),
                SpineSpec("tiny2", "tiny2.xhtml", tinyHtml("Prologue", "A short prologue.")),
                SpineSpec("full1", "full1.xhtml", fullHtml("Opening Act", 220, "one")),
                SpineSpec("full2", "full2.xhtml", fullHtml("Second Act", 220, "two")),
                SpineSpec("full3", "full3.xhtml", fullHtml("Third Act", 220, "three")),
                SpineSpec("full4", "full4.xhtml", fullHtml("Fourth Act", 220, "four"))
            ),
            tocLinks = toc
        )

        val (first, lazy, allReads) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf(
                "OEBPS/nav.xhtml",
                "OEBPS/img.xhtml",
                "OEBPS/empty.xhtml",
                "OEBPS/boiler.xhtml",
                "OEBPS/tiny1.xhtml",
                "OEBPS/tiny2.xhtml",
                "OEBPS/full1.xhtml",
                "OEBPS/full2.xhtml"
            )
        )
        assertNotNull(first)
        assertEquals(1, first!!.index)
        assertEquals("Opening Act", first.title)
        assertEquals("OEBPS/full1.xhtml", first.href)
        assertEquals(
            listOf("Epigraph", "Prologue", "Opening Act"),
            first.blocks.filter { it.kind == BLOCK_HEADING }.map { it.text }
        )
        assertFalse("non-linear entry must not be read", "OEBPS/nonlinear.xhtml" in allReads)
        assertEquals(4, lazy.structure.chapters.size)
    }

    @Test
    fun tinyBetweenFirstAndSecond_waitsForSecondFullChapterAndStopsEarly() {
        val epub = writeEpub(
            name = "tiny-between.epub",
            specs = listOf(
                SpineSpec("full1", "full1.xhtml", fullHtml("Chapter One", 220, "one")),
                SpineSpec("tinyMid", "tinyMid.xhtml", tinyHtml("Interlude", "Brief bridge note.")),
                SpineSpec("full2", "full2.xhtml", fullHtml("Chapter Two", 220, "two")),
                SpineSpec("full3", "full3.xhtml", fullHtml("Chapter Three", 220, "three")),
                SpineSpec("full4", "full4.xhtml", fullHtml("Chapter Four", 220, "four"))
            )
        )

        val (first, lazy, _) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf(
                "OEBPS/full1.xhtml",
                "OEBPS/tinyMid.xhtml",
                "OEBPS/full2.xhtml"
            )
        )
        assertNotNull(first)
        assertEquals("Chapter One", first!!.title)
        assertFalse(first.blocks.any { it.text.contains("Brief bridge note.") })
        assertEquals(4, lazy.structure.chapters.size)
        assertEquals("Chapter Two", lazy.structure.chapters[1].title)
        assertTrue(lazy.structure.chapters[1].blocks.any { it.text.contains("Brief bridge note.") })
    }

    @Test
    fun trailingTiniesAfterSingleFullChapter_foldsBackwardBeforeEmit() {
        val epub = writeEpub(
            name = "trailing-tinies-single.epub",
            specs = listOf(
                SpineSpec("full1", "full1.xhtml", fullHtml("Only Full", 220, "main")),
                SpineSpec("tail1", "tail1.xhtml", tinyHtml("Afterword", "Short afterword text.")),
                SpineSpec("tail2", "tail2.xhtml", tinyHtml("Colophon", "Short colophon text."))
            )
        )

        val (first, lazy, _) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf(
                "OEBPS/full1.xhtml",
                "OEBPS/tail1.xhtml",
                "OEBPS/tail2.xhtml"
            )
        )
        assertNotNull(first)
        assertEquals(1, lazy.structure.chapters.size)
        assertEquals("Only Full", first!!.title)
        assertEquals("OEBPS/full1.xhtml", first.href)
        assertTrue(first.blocks.any { it.text.contains("Short afterword text.") })
        assertTrue(first.blocks.any { it.text.contains("Short colophon text.") })
        assertTrue(lazy.structure.drops.any { it.contains("merged trailing tiny chapter(s)") })
    }

    @Test
    fun leadingAndTrailingTiniesAroundSingleFullChapter_matchesEager() {
        val epub = writeEpub(
            name = "sandwich-single.epub",
            specs = listOf(
                SpineSpec("lead", "lead.xhtml", tinyHtml("Lead", "Opening epigraph.")),
                SpineSpec("full1", "full1.xhtml", fullHtml("Main Chapter", 220, "center")),
                SpineSpec("tail", "tail.xhtml", tinyHtml("Tail", "Closing postscript."))
            )
        )

        val (first, lazy, _) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf(
                "OEBPS/lead.xhtml",
                "OEBPS/full1.xhtml",
                "OEBPS/tail.xhtml"
            )
        )
        assertNotNull(first)
        assertEquals(1, lazy.structure.chapters.size)
        assertEquals("Main Chapter", first!!.title)
        assertTrue(first.blocks.any { it.text.contains("Opening epigraph.") })
        assertTrue(first.blocks.any { it.text.contains("Closing postscript.") })
    }

    @Test
    fun allTinyChapters_combinesIntoSingleChapterWithLastOrFirstTitle() {
        val untitledLast = writeEpub(
            name = "all-tiny-fallback-first.epub",
            specs = listOf(
                SpineSpec("t1", "t1.xhtml", tinyHtml("First Tiny", "Part one.")),
                SpineSpec("t2", "t2.xhtml", tinyHtml("Middle Tiny", "Part two.")),
                SpineSpec("t3", "t3.xhtml", tinyHtml(null, "Part three."))
            )
        )
        val (firstA, lazyA, _) = assertLazyMatchesEager(
            file = untitledLast,
            expectedReadsBeforeFirst = listOf("OEBPS/t1.xhtml", "OEBPS/t2.xhtml", "OEBPS/t3.xhtml")
        )
        assertNotNull(firstA)
        assertEquals(1, lazyA.structure.chapters.size)
        assertEquals("First Tiny", firstA!!.title)
        assertEquals("OEBPS/t1.xhtml", firstA.href)
        assertTrue(lazyA.structure.drops.any { it.contains("all chapters tiny") })

        val titledLast = writeEpub(
            name = "all-tiny-last-title.epub",
            specs = listOf(
                SpineSpec("t1", "t1.xhtml", tinyHtml("First Tiny", "Part one.")),
                SpineSpec("t2", "t2.xhtml", tinyHtml("Last Tiny", "Part two."))
            )
        )
        val (firstB, lazyB, _) = assertLazyMatchesEager(
            file = titledLast,
            expectedReadsBeforeFirst = listOf("OEBPS/t1.xhtml", "OEBPS/t2.xhtml")
        )
        assertNotNull(firstB)
        assertEquals(1, lazyB.structure.chapters.size)
        assertEquals("Last Tiny", firstB!!.title)
    }

    @Test
    fun singleChapterBooks_noMergeDropsAndTrailingNavSkippedBeforeEmit() {
        val singleTiny = writeEpub(
            name = "single-tiny.epub",
            specs = listOf(
                SpineSpec("only", "only.xhtml", tinyHtml(null, "Just a short single chapter."))
            )
        )
        val (firstTiny, lazyTiny, _) = assertLazyMatchesEager(
            file = singleTiny,
            expectedReadsBeforeFirst = listOf("OEBPS/only.xhtml")
        )
        assertNotNull(firstTiny)
        assertEquals(1, firstTiny!!.index)
        assertEquals("Chapter 1", firstTiny.title)
        assertTrue(lazyTiny.structure.drops.isEmpty())

        val singleFullWithTrailingNav = writeEpub(
            name = "single-full-trailing-nav.epub",
            specs = listOf(
                SpineSpec("only", "only.xhtml", fullHtml("Lone Chapter", 220, "solo")),
                SpineSpec("nav", "nav.xhtml", navXhtml(listOf("only.xhtml" to "Lone Chapter")), isNav = true)
            )
        )
        val (firstFull, lazyFull, allReads) = assertLazyMatchesEager(
            file = singleFullWithTrailingNav,
            expectedReadsBeforeFirst = listOf("OEBPS/only.xhtml")
        )
        assertNotNull(firstFull)
        assertEquals("Lone Chapter", firstFull!!.title)
        assertEquals(listOf("OEBPS/only.xhtml", "OEBPS/nav.xhtml"), allReads)
        assertTrue(lazyFull.structure.drops.any { it.contains("nav/TOC") })
    }

    @Test
    fun twoFullChaptersPlusTrailingTiny_emitsFirstBeforeTrailingTiny() {
        val epub = writeEpub(
            name = "two-full-trailing-tiny.epub",
            specs = listOf(
                SpineSpec("full1", "full1.xhtml", fullHtml("First Full", 220, "one")),
                SpineSpec("full2", "full2.xhtml", fullHtml("Second Full", 220, "two")),
                SpineSpec("tail", "tail.xhtml", tinyHtml("Epilogue", "Tiny epilogue note."))
            )
        )

        val (first, lazy, allReads) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf("OEBPS/full1.xhtml", "OEBPS/full2.xhtml")
        )
        assertNotNull(first)
        assertEquals(2, lazy.structure.chapters.size)
        assertFalse(first!!.blocks.any { it.text.contains("Tiny epilogue note.") })
        assertTrue(lazy.structure.chapters[1].blocks.any { it.text.contains("Tiny epilogue note.") })
        assertEquals(listOf("OEBPS/full1.xhtml", "OEBPS/full2.xhtml", "OEBPS/tail.xhtml"), allReads)
    }

    @Test
    fun untitledChaptersWarningsUnreadableAndFootnotes_preservesNumberingIdsTitlesAndDropOrder() {
        val jpegCover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val epub = writeEpub(
            name = "warnings-ids-order.epub",
            language = "fr",
            danglingSpineIdref = "dangling-ref",
            coverBytes = jpegCover,
            tocLinks = listOf("full3.xhtml" to "TOC Three"),
            specs = listOf(
                SpineSpec(
                    "full1",
                    "full1.xhtml",
                    fullHtml(null, 220, "one", extra = "<p>Copyright 2026 Test Press.</p>")
                ),
                SpineSpec("full2", "full2.xhtml", fullHtml("Heading Two", 220, "two")),
                SpineSpec("ghost", "ghost.xhtml", null),
                SpineSpec("full3", "full3.xhtml", fullHtml("Inner Heading Three", 220, "three")),
                SpineSpec(
                    "full4",
                    "full4.xhtml",
                    fullHtml(null, 220, "four", extra = "<p>Final line.<sup>[1]</sup></p>")
                )
            )
        )

        val (first, lazy, _) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf("OEBPS/full1.xhtml", "OEBPS/full2.xhtml")
        )
        assertNotNull(first)
        assertEquals(1, first!!.index)
        assertEquals("Chapter 1", first.title)
        assertEquals(listOf(1, 2, 3, 4), lazy.structure.chapters.map { it.index })
        assertEquals(
            listOf("Chapter 1", "Heading Two", "TOC Three", "Chapter 4"),
            lazy.structure.chapters.map { it.title }
        )
        assertEquals("OEBPS/cover.jpg", lazy.book.coverEntry)
        assertEquals(DeviceBookIds.idForSha256(lazy.book.sha256Hex), lazy.bookId)
        assertTrue(lazy.book.warnings.any { it.contains("not English") })
        assertTrue(lazy.book.warnings.any { it.contains("dangling-ref") })

        val footnoteIdx = lazy.structure.drops.indexOfFirst { it.contains("footnote") }
        val boilerplateIdx = lazy.structure.drops.indexOfFirst { it.contains("boilerplate") }
        assertTrue("parse drops must precede cleaning drops", footnoteIdx in 0 until boilerplateIdx)
    }

    @Test
    fun emptyBookAllDropped_neverCallsOnFirstAndMatchesEager() {
        val epub = writeEpub(
            name = "empty-all-dropped.epub",
            specs = listOf(
                SpineSpec("nav", "nav.xhtml", navXhtml(emptyList()), isNav = true),
                SpineSpec("img", "img.xhtml", "<html><body><img src=\"cover.jpg\"/></body></html>"),
                SpineSpec("empty", "empty.xhtml", "<html><body><p>   </p></body></html>")
            )
        )

        val (first, lazy, _) = assertLazyMatchesEager(file = epub)
        assertNull(first)
        assertTrue(lazy.structure.chapters.isEmpty())
    }

    @Test
    fun wordCountBoundary_199IsTiny200IsFull() {
        val epub = writeEpub(
            name = "boundary-199-200.epub",
            specs = listOf(
                SpineSpec("c199", "c199.xhtml", fullHtml(null, 199, "tiny")),
                SpineSpec("c200a", "c200a.xhtml", fullHtml(null, 200, "first")),
                SpineSpec("c200b", "c200b.xhtml", fullHtml(null, 200, "second")),
                SpineSpec("c200c", "c200c.xhtml", fullHtml(null, 200, "third"))
            )
        )

        val (first, lazy, _) = assertLazyMatchesEager(
            file = epub,
            expectedReadsBeforeFirst = listOf(
                "OEBPS/c199.xhtml",
                "OEBPS/c200a.xhtml",
                "OEBPS/c200b.xhtml"
            )
        )
        assertNotNull(first)
        assertEquals(399, first!!.wordCount)
        assertEquals("OEBPS/c200a.xhtml", first.href)
        assertEquals(3, lazy.structure.chapters.size)
    }

    @Test
    fun cancellationAfterFirstChapterStopsSpineReadsAndAllowsRetry() = runBlocking {
        val file = BaselineBooks.create(workDir, "epub", 5)
        val reads = mutableListOf<String>()
        val job = launch {
            lazyEpub(file, onFirst = { cancel() }, onReadEntry = { reads.add(it) })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(2, reads.size)
        assertEquals(eagerEpub(file), lazyEpub(file) {})
    }

    private data class AssertionOutcome(
        val first: IngestChapter?,
        val lazy: StructuredEpub,
        val allReads: List<String>
    )

    private fun assertLazyMatchesEager(
        file: File,
        expectedReadsBeforeFirst: List<String>? = null
    ): AssertionOutcome = runBlocking {
        val eager = eagerEpub(file)
        val emitted = ArrayList<IngestChapter>()
        val reads = ArrayList<String>()
        var readsAtFirst: List<String>? = null

        val lazy = lazyEpub(
            file = file,
            onFirst = { chapter ->
                emitted.add(chapter)
                if (readsAtFirst == null) readsAtFirst = reads.toList()
            },
            onReadEntry = { entry -> reads.add(entry) }
        )

        assertEquals(eager, lazy)
        if (eager.structure.chapters.isEmpty()) {
            assertTrue("expected no onFirst callback for empty book", emitted.isEmpty())
        } else {
            assertEquals("expected exactly one onFirst callback", 1, emitted.size)
            assertEquals(eager.structure.chapters.first(), emitted.single())
            if (expectedReadsBeforeFirst != null) {
                assertEquals(expectedReadsBeforeFirst, readsAtFirst)
            }
        }
        AssertionOutcome(emitted.firstOrNull(), lazy, reads.toList())
    }

    private data class SpineSpec(
        val id: String,
        val href: String,
        val html: String?,
        val linear: Boolean = true,
        val isNav: Boolean = false
    )

    private fun writeEpub(
        name: String,
        specs: List<SpineSpec>,
        tocLinks: List<Pair<String, String>> = emptyList(),
        language: String = "en",
        danglingSpineIdref: String? = null,
        coverBytes: ByteArray? = null
    ): File {
        val target = File(workDir, name)
        val addSeparateNav = tocLinks.isNotEmpty() && specs.none { it.isNav }
        val opf = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bookid\">\n")
            append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n")
            append("<dc:identifier id=\"bookid\">urn:test:").append(name).append("</dc:identifier>\n")
            append("<dc:title>Test ").append(name).append("</dc:title>\n")
            append("<dc:creator>Test Author</dc:creator>\n")
            append("<dc:language>").append(language).append("</dc:language>\n")
            if (coverBytes != null) {
                append("<meta name=\"cover\" content=\"cover-img\"/>\n")
            }
            append("</metadata>\n<manifest>\n")
            if (addSeparateNav) {
                append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
            }
            if (coverBytes != null) {
                append("<item id=\"cover-img\" href=\"cover.jpg\" media-type=\"image/jpeg\"/>\n")
            }
            for (spec in specs) {
                val props = if (spec.isNav) " properties=\"nav\"" else ""
                append("<item id=\"").append(spec.id).append("\" href=\"").append(spec.href)
                    .append("\" media-type=\"application/xhtml+xml\"").append(props).append("/>\n")
            }
            append("</manifest>\n<spine>\n")
            if (danglingSpineIdref != null) {
                append("<itemref idref=\"").append(danglingSpineIdref).append("\"/>\n")
            }
            for (spec in specs) {
                val linearAttr = if (spec.linear) "yes" else "no"
                append("<itemref idref=\"").append(spec.id).append("\" linear=\"").append(linearAttr).append("\"/>\n")
            }
            append("</spine>\n</package>\n")
        }

        val entries = LinkedHashMap<String, ByteArray>()
        entries["mimetype"] = "application/epub+zip".toByteArray(Charsets.US_ASCII)
        entries["META-INF/container.xml"] = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">\n" +
                "<rootfiles>\n" +
                "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/>\n" +
                "</rootfiles>\n</container>\n"
            ).toByteArray(Charsets.UTF_8)
        entries["OEBPS/content.opf"] = opf.toByteArray(Charsets.UTF_8)
        if (addSeparateNav) {
            entries["OEBPS/nav.xhtml"] = navXhtml(tocLinks).toByteArray(Charsets.UTF_8)
        }
        if (coverBytes != null) {
            entries["OEBPS/cover.jpg"] = coverBytes
        }
        for (spec in specs) {
            if (spec.html != null) {
                entries["OEBPS/${spec.href}"] = spec.html.toByteArray(Charsets.UTF_8)
            }
        }

        ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zip ->
            for ((entryName, bytes) in entries) {
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return target
    }

    private fun navXhtml(links: List<Pair<String, String>>): String {
        val items = links.joinToString("") { (href, title) ->
            "<li><a href=\"$href\">$title</a></li>"
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\">\n" +
            "<head><title>Contents</title></head>\n" +
            "<body><nav epub:type=\"toc\"><ol>$items</ol></nav></body>\n" +
            "</html>\n"
    }

    private fun words(count: Int, prefix: String): String =
        (1..count).joinToString(" ") { "$prefix$it" }

    private fun fullHtml(
        heading: String?,
        bodyWords: Int,
        prefix: String,
        extra: String = ""
    ): String {
        val headingTag = heading?.let { "<h1>$it</h1>" } ?: ""
        return "<html><body>$headingTag<p>${words(bodyWords, prefix)}</p>$extra</body></html>"
    }

    private fun tinyHtml(heading: String?, body: String): String {
        val headingTag = heading?.let { "<h1>$it</h1>" } ?: ""
        return "<html><body>$headingTag<p>$body</p></body></html>"
    }
}
