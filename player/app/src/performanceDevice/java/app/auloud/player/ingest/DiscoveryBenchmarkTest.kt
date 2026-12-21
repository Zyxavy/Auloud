package app.auloud.player.ingest

import android.os.Bundle
import android.os.Debug
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

class DiscoveryBenchmarkTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    private data class StructuredBook(
        val bookId: String,
        val payload: Any,
        val structure: StructureResult
    )

    private data class DiscoverySample(
        val book: StructuredBook,
        val firstChapter: IngestChapter,
        val firstMs: Double,
        val completeMs: Double,
        val pssStartKb: Long,
        val pssPeakKb: Long,
        val samples: Int
    )

    private data class SplitTagSample(
        val dialogues: List<ChapterDialogue>,
        val warnings: List<String>,
        val splitMs: Double,
        val tagMs: Double,
        val splitTagMs: Double,
        val firstSplitTagMs: Double,
        val sentences: Int,
        val dialogueSentences: Int
    )

    private data class ReferenceBook(
        val book: StructuredBook,
        val firstChapter: IngestChapter,
        val dialogues: List<ChapterDialogue>,
        val warnings: List<String>
    )

    @Test
    fun pairedDiscoveryBenchmark() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val pairs = args.getString("pairs", "5").toInt()
        val warmups = args.getString("warmups", "1").toInt()
        val counts = parseCounts(args)
        val formats = parseFormats(args)
        require(pairs > 0 && warmups >= 0) {
            "Expected pairs > 0 and warmups >= 0, got pairs=$pairs warmups=$warmups"
        }

        val dir = File(context.cacheDir, "discovery-benchmark-${UUID.randomUUID()}")
        check(dir.mkdir()) { "Could not create $dir" }
        try {
            for (count in counts) {
                for (format in formats) {
                    val source = BaselineBooks.create(dir, format, count)
                    var reference: ReferenceBook? = null

                    repeat(warmups) {
                        for (side in listOf("eager", "lazy")) {
                            val discovery = measureDiscovery(source, format, side)
                            val splitTag = measureSplitAndTag(discovery.book.structure.chapters)
                            if (reference == null) {
                                check(side == "eager")
                                reference = validateReference(format, count, discovery, splitTag)
                            }
                            validateParity(format, count, side, discovery, splitTag, reference!!)
                        }
                    }

                    for (pair in 1..pairs) {
                        val sides = if (pair % 2 == 1) {
                            listOf("eager", "lazy")
                        } else {
                            listOf("lazy", "eager")
                        }
                        for ((slot, side) in sides.withIndex()) {
                            val discovery = measureDiscovery(source, format, side)
                            val splitTag = measureSplitAndTag(discovery.book.structure.chapters)
                            if (reference == null) {
                                check(side == "eager")
                                reference = validateReference(format, count, discovery, splitTag)
                            }
                            validateParity(format, count, side, discovery, splitTag, reference!!)

                            val row = JSONObject()
                                .put("benchmark", "discovery")
                                .put("format", format)
                                .put("side", side)
                                .put("pair", pair)
                                .put("order", slot + 1)
                                .put("count", count)
                                .put("chapters", discovery.book.structure.chapters.size)
                                .put("words", discovery.book.structure.chapters.sumOf { it.wordCount })
                                .put("sentences", splitTag.sentences)
                                .put("dialogue_sentences", splitTag.dialogueSentences)
                                .put("first_ms", discovery.firstMs)
                                .put("complete_ms", discovery.completeMs)
                                .put("split_ms", splitTag.splitMs)
                                .put("tag_ms", splitTag.tagMs)
                                .put("split_tag_ms", splitTag.splitTagMs)
                                .put("first_split_tag_ms", splitTag.firstSplitTagMs)
                                .put("pss_start_kb", discovery.pssStartKb)
                                .put("pss_peak_kb", discovery.pssPeakKb)
                                .put("samples", discovery.samples)
                            runner.sendStatus(0, Bundle().apply {
                                putString("performanceMeasurements", row.toString())
                            })
                        }
                    }

                    verifyEarlyEmit(source, format, count, reference!!)
                }
            }
        } finally {
            check(dir.deleteRecursively()) { "Could not remove $dir" }
        }
    }

    private suspend fun measureDiscovery(
        source: File,
        format: String,
        side: String
    ): DiscoverySample = coroutineScope {
        val baseline = Debug.getPss()
        var peak = baseline
        var samples = 1
        fun sample() {
            peak = maxOf(peak, Debug.getPss())
            samples++
        }
        val sampler = launch(Dispatchers.Default) {
            while (true) {
                delay(100)
                sample()
            }
        }

        var firstChapter: IngestChapter? = null
        var firstCount = 0
        var firstAt = 0L
        fun recordFirst(chapter: IngestChapter) {
            firstCount++
            if (firstChapter == null) {
                firstChapter = chapter
                firstAt = System.nanoTime()
            }
        }

        val start = System.nanoTime()
        var complete = 0L
        val book = try {
            val resolved = when (format) {
                "epub" -> {
                    val result = if (side == "eager") {
                        eagerEpub(source).also {
                            it.structure.chapters.firstOrNull()?.let(::recordFirst)
                        }
                    } else {
                        lazyEpub(source) { recordFirst(it) }
                    }
                    StructuredBook(result.bookId, result, result.structure)
                }
                "pdf" -> {
                    val result = if (side == "eager") {
                        eagerPdf(source, context) { recordFirst(it) }
                    } else {
                        lazyPdf(source, context) { recordFirst(it) }
                    }
                    StructuredBook(result.bookId, result, result.structure)
                }
                else -> error("Unsupported format '$format'")
            }
            complete = System.nanoTime()
            resolved
        } finally {
            sampler.cancelAndJoin()
        }
        sample()

        check(firstCount == 1) { "$format/$side expected onFirst once, got $firstCount" }
        val first = checkNotNull(firstChapter) { "$format/$side missing first chapter" }
        check(firstAt - start >= 0L && complete - firstAt >= 0L) {
            "$format/$side out-of-order discovery timestamps"
        }

        DiscoverySample(
            book = book,
            firstChapter = first,
            firstMs = nanosToMs(firstAt - start),
            completeMs = nanosToMs(complete - start),
            pssStartKb = baseline,
            pssPeakKb = peak,
            samples = samples
        )
    }

    private fun measureSplitAndTag(chapters: List<IngestChapter>): SplitTagSample {
        val warnings = ArrayList<String>()
        val dialogues = ArrayList<ChapterDialogue>(chapters.size)
        var splitNs = 0L
        var tagNs = 0L
        var firstSplitTagNs = 0L
        val start = System.nanoTime()
        for ((index, chapter) in chapters.withIndex()) {
            val splitStart = System.nanoTime()
            val split = SentenceSplitter.splitChapter(chapter, warnings)
            val tagStart = System.nanoTime()
            val dialogue = DialogueTagger.tagChapter(chapter, split, warnings)
            val tagEnd = System.nanoTime()
            splitNs += tagStart - splitStart
            tagNs += tagEnd - tagStart
            if (index == 0) firstSplitTagNs = tagEnd - splitStart
            dialogues.add(dialogue)
        }
        val totalNs = System.nanoTime() - start

        var sentences = 0
        var dialogueSentences = 0
        for (chapter in dialogues) {
            for (block in chapter.blocks) {
                sentences += block.sentences.size
                for (sentence in block.sentences) {
                    if (sentence.kind == KIND_DIALOGUE) dialogueSentences++
                }
            }
        }
        return SplitTagSample(
            dialogues = dialogues,
            warnings = warnings,
            splitMs = nanosToMs(splitNs),
            tagMs = nanosToMs(tagNs),
            splitTagMs = nanosToMs(totalNs),
            firstSplitTagMs = nanosToMs(firstSplitTagNs),
            sentences = sentences,
            dialogueSentences = dialogueSentences
        )
    }

    private fun validateReference(
        format: String,
        count: Int,
        discovery: DiscoverySample,
        splitTag: SplitTagSample
    ): ReferenceBook {
        val expectedChapters = expectedChapterCount(format, count)
        val chapters = discovery.book.structure.chapters
        check(chapters.size == expectedChapters) {
            "$format count=$count expected $expectedChapters chapters, got ${chapters.size}"
        }
        check(discovery.firstChapter == chapters.first()) {
            "$format count=$count first chapter differed from final chapter 1"
        }
        check(
            discovery.firstChapter.index == 1 &&
                discovery.firstChapter.blocks.isNotEmpty() &&
                discovery.firstChapter.wordCount > 0
        ) {
            "$format count=$count invalid first chapter"
        }
        check(chapters.map { it.index } == (1..expectedChapters).toList()) {
            "$format count=$count non-consecutive chapter indices"
        }
        if (format == "pdf") {
            val pages = chapters.flatMap { chapter ->
                chapter.blocks.mapNotNull { it.page }
            }.toSet()
            check(pages == (1..count).toSet()) {
                "pdf count=$count expected pages 1..$count, got ${pages.size}"
            }
        }
        check(splitTag.dialogues.size == chapters.size) {
            "$format count=$count dialogue chapter count mismatch"
        }

        for ((chapter, dialogue) in chapters.zip(splitTag.dialogues)) {
            check(dialogue.chapter == chapter.index) {
                "$format chapter ${chapter.index} dialogue index ${dialogue.chapter}"
            }
            check(dialogue.blocks.size == chapter.blocks.size) {
                "$format chapter ${chapter.index} block count mismatch"
            }
            var expectedSid = 1
            var chapterDialogueCount = 0
            for ((pos, pair) in chapter.blocks.zip(dialogue.blocks).withIndex()) {
                val (block, taggedBlock) = pair
                val blockId = pos + 1
                check(taggedBlock.block == blockId && taggedBlock.kind == block.kind) {
                    "$format chapter ${chapter.index} block $blockId metadata mismatch"
                }
                when (block.kind) {
                    BLOCK_HEADING -> if (block.text.isNotEmpty()) {
                        check(
                            taggedBlock.sentences.size == 1 &&
                                taggedBlock.sentences[0].text == block.text
                        ) {
                            "$format chapter ${chapter.index} heading block $blockId text mismatch"
                        }
                    }
                    BLOCK_PARA, BLOCK_QUOTE -> {
                        check(taggedBlock.sentences.isNotEmpty()) {
                            "$format chapter ${chapter.index} block $blockId has no sentences"
                        }
                        val joined = taggedBlock.sentences.joinToString("") { it.text }
                        check(joined == block.text) {
                            "$format chapter ${chapter.index} block $blockId text round-trip mismatch"
                        }
                    }
                }
                for (sentence in taggedBlock.sentences) {
                    check(sentence.sid == expectedSid) {
                        "$format chapter ${chapter.index} expected sid $expectedSid, got ${sentence.sid}"
                    }
                    check(sentence.chapter == chapter.index && sentence.block == blockId) {
                        "$format chapter ${chapter.index} sid ${sentence.sid} coordinates mismatch"
                    }
                    val validRole =
                        (sentence.kind == KIND_NARRATION && sentence.speaker == SPEAKER_NARRATOR) ||
                            (sentence.kind == KIND_DIALOGUE && sentence.speaker == SPEAKER_DIALOGUE)
                    check(validRole) {
                        "$format chapter ${chapter.index} sid ${sentence.sid} invalid role ${sentence.kind}/${sentence.speaker}"
                    }
                    if (sentence.kind == KIND_DIALOGUE) chapterDialogueCount++
                    expectedSid++
                }
            }
            check(expectedSid > 1) { "$format chapter ${chapter.index} produced no sentences" }
            check(chapterDialogueCount > 0) {
                "$format chapter ${chapter.index} produced no dialogue sentences"
            }
        }
        check(splitTag.sentences > 0 && splitTag.dialogueSentences > 0) {
            "$format count=$count expected non-empty sentences and dialogue"
        }
        return ReferenceBook(
            book = discovery.book,
            firstChapter = discovery.firstChapter,
            dialogues = splitTag.dialogues,
            warnings = splitTag.warnings
        )
    }

    private fun validateParity(
        format: String,
        count: Int,
        side: String,
        discovery: DiscoverySample,
        splitTag: SplitTagSample,
        reference: ReferenceBook
    ) {
        check(discovery.firstChapter == discovery.book.structure.chapters.first()) {
            "$format/$side count=$count first chapter differed from own final chapter 1"
        }
        check(discovery.firstChapter == reference.firstChapter) {
            "$format/$side count=$count first chapter differed from eager reference"
        }
        check(discovery.book == reference.book) {
            "$format/$side count=$count final book or structure differed from eager reference"
        }
        check(splitTag.dialogues == reference.dialogues) {
            "$format/$side count=$count sentences or dialogue differed from eager reference"
        }
        check(splitTag.warnings == reference.warnings) {
            "$format/$side count=$count split/tag warnings differed from eager reference"
        }
        check(
            discovery.pssStartKb > 0L &&
                discovery.pssPeakKb >= discovery.pssStartKb &&
                discovery.samples >= 2
        ) {
            "$format/$side count=$count invalid PSS samples: " +
                "start=${discovery.pssStartKb} peak=${discovery.pssPeakKb} samples=${discovery.samples}"
        }
    }

    private suspend fun verifyEarlyEmit(
        source: File,
        format: String,
        count: Int,
        reference: ReferenceBook
    ) {
        if (format == "epub") {
            val reads = ArrayList<String>()
            var readsAtFirst: List<String>? = null
            var first: IngestChapter? = null
            val result = lazyEpub(
                file = source,
                onFirst = { chapter ->
                    check(first == null) { "epub count=$count emitted onFirst twice" }
                    first = chapter
                    readsAtFirst = reads.toList()
                },
                onReadEntry = { entry -> reads.add(entry) }
            )
            check(first == reference.firstChapter) { "epub count=$count early first mismatch" }
            check(StructuredBook(result.bookId, result, result.structure) == reference.book) {
                "epub count=$count early final mismatch"
            }
            val expectedBeforeFirst = minOf(2, count)
            check(readsAtFirst?.size == expectedBeforeFirst) {
                "epub count=$count expected $expectedBeforeFirst spine reads before onFirst, got $readsAtFirst"
            }
            check(reads.size == count) {
                "epub count=$count expected $count total spine reads, got ${reads.size}"
            }
        } else {
            val ranges = ArrayList<IntRange>()
            var rangesAtFirst: List<IntRange>? = null
            var first: IngestChapter? = null
            val result = lazyPdf(
                file = source,
                appContext = context,
                onFirst = { chapter ->
                    check(first == null) { "pdf count=$count emitted onFirst twice" }
                    first = chapter
                    rangesAtFirst = ranges.toList()
                },
                onReadRange = { firstPage, lastPage -> ranges.add(firstPage..lastPage) }
            )
            check(first == reference.firstChapter) { "pdf count=$count early first mismatch" }
            check(StructuredBook(result.bookId, result, result.structure) == reference.book) {
                "pdf count=$count early final mismatch"
            }
            val expectedFirstRange = listOf(1..minOf(PdfStructure.PAGES_PER_CHAPTER, count))
            check(rangesAtFirst == expectedFirstRange) {
                "pdf count=$count expected $expectedFirstRange before onFirst, got $rangesAtFirst"
            }
            val expectedTotalRanges = expectedChapterCount("pdf", count)
            check(ranges.size == expectedTotalRanges) {
                "pdf count=$count expected $expectedTotalRanges total ranges, got ${ranges.size}"
            }
        }

        val firstWarnings = ArrayList<String>()
        val firstSplit = SentenceSplitter.splitChapter(reference.firstChapter, firstWarnings)
        val firstDialogue = DialogueTagger.tagChapter(reference.firstChapter, firstSplit, firstWarnings)
        check(firstDialogue == reference.dialogues.first()) {
            "$format count=$count standalone first-chapter dialogue mismatch"
        }
    }

    private fun parseCounts(args: Bundle): List<Int> {
        val raw = args.getString("counts") ?: args.getString("count") ?: "20,100"
        val counts = raw.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toInt() }
        require(counts.isNotEmpty() && counts.all { it > 0 }) {
            "Expected positive integer counts, got '$raw'"
        }
        return counts
    }

    private fun parseFormats(args: Bundle): List<String> {
        val raw = args.getString("formats") ?: args.getString("format") ?: "epub,pdf"
        val formats = raw.split(',')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        require(formats.isNotEmpty() && formats.all { it == "epub" || it == "pdf" }) {
            "Expected epub and/or pdf formats, got '$raw'"
        }
        return formats
    }

    private fun expectedChapterCount(format: String, count: Int): Int =
        if (format == "epub") count else 1 + (count - 1) / PdfStructure.PAGES_PER_CHAPTER

    private fun nanosToMs(nanos: Long): Double = nanos / 1_000_000.0
}
