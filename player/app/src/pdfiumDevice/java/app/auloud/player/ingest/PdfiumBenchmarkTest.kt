// SPDX-License-Identifier: Apache-2.0
package app.auloud.player.ingest

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfPasswordException
import io.legere.pdfiumandroid.PdfiumCore
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfiumBenchmarkTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    private data class ExtractionResult(
        val side: String,
        val pageCount: Int,
        val ranges: Int,
        val title: String?,
        val author: String?,
        val pages: List<String>,
        val paragraphsByPage: List<List<String>>,
        val openMs: Double,
        val firstRangeMs: Double,
        val extractMs: Double,
        val closeMs: Double,
        val completeMs: Double,
        val pssStartKb: Long,
        val pssPeakKb: Long,
        val pssEndKb: Long,
        val pssSamples: Int,
        val pssDuringSamples: Int
    ) {
        val totalParagraphs: Int get() = paragraphsByPage.sumOf { it.size }
        val totalChars: Int get() = pages.sumOf { it.length }
        val emptyPages: Int get() = pages.count { it.isBlank() }
        val emptyParagraphPages: Int get() = paragraphsByPage.count { it.isEmpty() }
    }

    private data class ParityReport(
        val pageCountParity: Boolean,
        val titleParity: Boolean,
        val authorParity: Boolean,
        val exactParity: Boolean,
        val exactMatchingPages: Int,
        val exactDifferingPages: Int,
        val firstExactDiffPage: Int?,
        val firstExactDiffRefPreview: String?,
        val firstExactDiffCandPreview: String?,
        val paragraphsParity: Boolean,
        val paragraphsMatchingPages: Int,
        val paragraphsDifferingPages: Int,
        val firstParagraphsDiffPage: Int?,
        val firstParagraphsDiffRefPreview: String?,
        val firstParagraphsDiffCandPreview: String?,
        val flatTextParity: Boolean,
        val firstFlatDiffPage: Int?,
        val refParagraphCount: Int,
        val candParagraphCount: Int,
        val refCharCount: Int,
        val candCharCount: Int,
        val rejectionReasons: List<String>
    ) {
        val candidateRejected: Boolean get() = rejectionReasons.isNotEmpty()
        val verdict: String
            get() = when {
                candidateRejected -> VERDICT_REJECTED
                exactParity -> VERDICT_ACCEPTED_EXACT
                else -> VERDICT_ACCEPTED_NORMALIZED
            }

        fun toJson(): JSONObject = JSONObject()
            .put("page_count_parity", pageCountParity)
            .put("title_parity", titleParity)
            .put("author_parity", authorParity)
            .put("exact_parity", exactParity)
            .put("exact_matching_pages", exactMatchingPages)
            .put("exact_differing_pages", exactDifferingPages)
            .put("first_exact_diff_page", firstExactDiffPage ?: JSONObject.NULL)
            .put("first_exact_diff_ref_preview", firstExactDiffRefPreview ?: JSONObject.NULL)
            .put("first_exact_diff_cand_preview", firstExactDiffCandPreview ?: JSONObject.NULL)
            .put("paragraphs_parity", paragraphsParity)
            .put("paragraphs_matching_pages", paragraphsMatchingPages)
            .put("paragraphs_differing_pages", paragraphsDifferingPages)
            .put("first_paragraphs_diff_page", firstParagraphsDiffPage ?: JSONObject.NULL)
            .put("first_paragraphs_diff_ref_preview", firstParagraphsDiffRefPreview ?: JSONObject.NULL)
            .put("first_paragraphs_diff_cand_preview", firstParagraphsDiffCandPreview ?: JSONObject.NULL)
            .put("flat_text_parity", flatTextParity)
            .put("first_flat_diff_page", firstFlatDiffPage ?: JSONObject.NULL)
            .put("ref_paragraph_count", refParagraphCount)
            .put("cand_paragraph_count", candParagraphCount)
            .put("ref_char_count", refCharCount)
            .put("cand_char_count", candCharCount)
    }

    @Test
    fun pairedPdfExtractionBenchmark(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val counts = parseCounts(args)
        val pairs = args.getString("pairs", DEFAULT_PAIRS.toString()).toInt()
        val warmups = args.getString("warmups", DEFAULT_WARMUPS.toString()).toInt()
        require(pairs > 0 && warmups >= 0) {
            "Expected pairs > 0 and warmups >= 0, got pairs=$pairs warmups=$warmups"
        }

        val dir = File(context.cacheDir, "pdfium-bench-${UUID.randomUUID()}")
        check(dir.mkdir()) { "Could not create $dir" }
        try {
            for (count in counts) {
                val source = BaselineBooks.create(dir, "pdf", count)
                try {
                    runWorkload(source, count, pairs, warmups)
                } finally {
                    check(!source.exists() || source.delete()) { "Could not delete $source" }
                }
            }
        } finally {
            check(dir.deleteRecursively()) { "Could not remove $dir" }
        }
    }

    @Test
    fun sharedPdfFixturesAndPasswordParity(): Unit = runBlocking {
        val dir = File(context.cacheDir, "pdfium-fixtures-${UUID.randomUUID()}")
        check(dir.mkdir()) { "Could not create $dir" }
        try {
            val allRejectionReasons = ArrayList<String>()
            var allParagraphsParity = true
            var allExactParity = true
            val readableResults = ArrayList<String>()

            for ((name, assetPath) in READABLE_FIXTURES) {
                val file = copyAsset(dir, assetPath, "fixture-$name.pdf")
                try {
                    val ref = measureExtraction(file, SIDE_PDFBOX)
                    assertNonEmptyPages(ref, expectedPages = ref.pageCount, label = "$name/$SIDE_PDFBOX")

                    var cand: ExtractionResult? = null
                    var candError: Exception? = null
                    try {
                        cand = measureExtraction(file, SIDE_PDFIUM)
                    } catch (e: Exception) {
                        candError = e
                    }

                    val row = baseMeta("fixture")
                        .put("fixture", name)
                        .put("asset", assetPath)
                        .put("pdfbox_page_count", ref.pageCount)
                        .put("pdfbox_title", ref.title ?: JSONObject.NULL)
                        .put("pdfbox_author", ref.author ?: JSONObject.NULL)
                        .put("pdfbox_complete_ms", finite(ref.completeMs))
                        .put("pdfbox_pss_peak_kb", ref.pssPeakKb)

                    if (candError != null) {
                        val reason = "fixture:$name:candidate_exception:${candError.javaClass.simpleName}"
                        allParagraphsParity = false
                        allExactParity = false
                        allRejectionReasons.add(reason)
                        row.put("pdfium_error_class", candError.javaClass.name)
                            .put("pdfium_error_message", (candError.message ?: "").take(PREVIEW_CHARS))
                            .put("candidate_rejected", true)
                            .put("verdict", VERDICT_REJECTED)
                            .put("rejection_reasons", JSONArray(listOf(reason)))
                    } else {
                        val candidate = checkNotNull(cand)
                        val parity = compareToReference(ref, candidate)
                        val fixtureReasons = ArrayList(parity.rejectionReasons)
                        if (candidate.emptyPages > 0 || candidate.emptyParagraphPages > 0) {
                            fixtureReasons.add("empty_pages:${candidate.emptyPages}")
                        }
                        val rejected = fixtureReasons.isNotEmpty()
                        if (!parity.paragraphsParity || rejected) allParagraphsParity = false
                        if (!parity.exactParity || rejected) allExactParity = false
                        for (reason in fixtureReasons) allRejectionReasons.add("fixture:$name:$reason")

                        row.put("pdfium_page_count", candidate.pageCount)
                            .put("pdfium_title", candidate.title ?: JSONObject.NULL)
                            .put("pdfium_author", candidate.author ?: JSONObject.NULL)
                            .put("pdfium_complete_ms", finite(candidate.completeMs))
                            .put("pdfium_pss_peak_kb", candidate.pssPeakKb)
                            .put("parity", parity.toJson())
                            .put("candidate_rejected", rejected)
                            .put("verdict", if (rejected) VERDICT_REJECTED else parity.verdict)
                            .put("rejection_reasons", JSONArray(fixtureReasons))
                    }
                    readableResults.add(name)
                    emit(row)
                } finally {
                    check(!file.exists() || file.delete()) { "Could not delete $file" }
                }
            }

            val lockedFile = copyAsset(dir, LOCKED_FIXTURE_ASSET, "fixture-locked.pdf")
            val passwordParityOk: Boolean
            try {
                val pdfboxErr = captureOpenError { openPdfBook(lockedFile, context) }
                check(pdfboxErr is InvalidPasswordException) {
                    "Expected PDFBox InvalidPasswordException for $LOCKED_FIXTURE_ASSET, got $pdfboxErr"
                }
                val pdfiumErr = captureOpenError { PdfiumBook(lockedFile, context) }
                val pdfiumIsPassword = pdfiumErr is PdfPasswordException
                passwordParityOk = pdfiumIsPassword

                val pwReasons = ArrayList<String>()
                if (pdfiumErr == null) {
                    pwReasons.add("locked_opened_without_password")
                } else if (!pdfiumIsPassword) {
                    pwReasons.add("wrong_password_error:${pdfiumErr.javaClass.simpleName}")
                }
                for (reason in pwReasons) allRejectionReasons.add("fixture:locked:$reason")

                emit(
                    baseMeta("password_parity")
                        .put("fixture", "locked")
                        .put("asset", LOCKED_FIXTURE_ASSET)
                        .put("pdfbox_error_class", pdfboxErr.javaClass.name)
                        .put("pdfbox_is_password_error", true)
                        .put("pdfium_opened", pdfiumErr == null)
                        .put("pdfium_error_class", pdfiumErr?.javaClass?.name ?: JSONObject.NULL)
                        .put(
                            "pdfium_error_message",
                            pdfiumErr?.message?.take(PREVIEW_CHARS) ?: JSONObject.NULL
                        )
                        .put("pdfium_is_password_error", pdfiumIsPassword)
                        .put("password_error_parity", passwordParityOk)
                        .put("candidate_rejected", !passwordParityOk)
                        .put("verdict", if (passwordParityOk) VERDICT_ACCEPTED_EXACT else VERDICT_REJECTED)
                        .put("rejection_reasons", JSONArray(pwReasons))
                )
            } finally {
                check(!lockedFile.exists() || lockedFile.delete()) { "Could not delete $lockedFile" }
            }

            val fixturesRejected = allRejectionReasons.isNotEmpty()
            val summaryVerdict = when {
                fixturesRejected -> VERDICT_REJECTED
                allExactParity -> VERDICT_ACCEPTED_EXACT
                else -> VERDICT_ACCEPTED_NORMALIZED
            }
            emit(
                baseMeta("fixtures_summary")
                    .put("readable_fixtures", JSONArray(readableResults))
                    .put("password_fixture", "locked")
                    .put("all_paragraphs_parity", allParagraphsParity)
                    .put("all_exact_parity", allExactParity)
                    .put("password_error_parity", passwordParityOk)
                    .put("candidate_rejected", fixturesRejected)
                    .put("verdict", summaryVerdict)
                    .put("rejection_reasons", JSONArray(allRejectionReasons))
            )
        } finally {
            check(dir.deleteRecursively()) { "Could not remove $dir" }
        }
    }

    private suspend fun runWorkload(source: File, count: Int, pairs: Int, warmups: Int) {
        var reference: ExtractionResult? = null
        var firstCandidate: ExtractionResult? = null
        var candidateParity: ParityReport? = null

        fun checkAndTrack(sample: ExtractionResult, label: String): ParityReport? {
            assertNonEmptyPages(sample, expectedPages = count, label = label)
            return if (sample.side == SIDE_PDFBOX) {
                val ref = reference
                if (ref == null) {
                    check(!sample.title.isNullOrBlank() && !sample.author.isNullOrBlank()) {
                        "$label reference missing expected metadata"
                    }
                    reference = sample
                } else {
                    check(
                        sample.pages == ref.pages &&
                            sample.title == ref.title &&
                            sample.author == ref.author
                    ) {
                        "$label PDFBox reference was non-deterministic"
                    }
                }
                null
            } else {
                val ref = checkNotNull(reference) { "$label candidate ran before reference" }
                val baselineCand = firstCandidate
                if (baselineCand == null) {
                    firstCandidate = sample
                } else {
                    check(
                        sample.pages == baselineCand.pages &&
                            sample.title == baselineCand.title &&
                            sample.author == baselineCand.author
                    ) {
                        "$label PDFium candidate was non-deterministic"
                    }
                }
                compareToReference(ref, sample).also { candidateParity = it }
            }
        }

        repeat(warmups) { idx ->
            for (side in listOf(SIDE_PDFBOX, SIDE_PDFIUM)) {
                val sample = measureExtraction(source, side)
                checkAndTrack(sample, "count=$count/warmup=${idx + 1}/$side")
            }
        }

        val pdfboxRuns = ArrayList<ExtractionResult>(pairs)
        val pdfiumRuns = ArrayList<ExtractionResult>(pairs)

        for (pair in 1..pairs) {
            val sides = if (pair % 2 == 1) {
                listOf(SIDE_PDFBOX, SIDE_PDFIUM)
            } else {
                listOf(SIDE_PDFIUM, SIDE_PDFBOX)
            }
            for ((slot, side) in sides.withIndex()) {
                val sample = measureExtraction(source, side)
                val parity = checkAndTrack(sample, "count=$count/pair=$pair/$side")
                if (side == SIDE_PDFBOX) pdfboxRuns.add(sample) else pdfiumRuns.add(sample)

                val row = baseMeta("pair")
                    .put("count", count)
                    .put("ranges", sample.ranges)
                    .put("pair", pair)
                    .put("order", slot + 1)
                    .put("side", side)
                    .put("page_count", sample.pageCount)
                    .put("paragraphs", sample.totalParagraphs)
                    .put("chars", sample.totalChars)
                    .put("open_ms", finite(sample.openMs))
                    .put("first_range_ms", finite(sample.firstRangeMs))
                    .put("extract_ms", finite(sample.extractMs))
                    .put("close_ms", finite(sample.closeMs))
                    .put("complete_ms", finite(sample.completeMs))
                    .put("pss_start_kb", sample.pssStartKb)
                    .put("pss_peak_kb", sample.pssPeakKb)
                    .put("pss_end_kb", sample.pssEndKb)
                    .put("pss_delta_peak_kb", sample.pssPeakKb - sample.pssStartKb)
                    .put("pss_samples", sample.pssSamples)
                    .put("pss_during_samples", sample.pssDuringSamples)
                if (parity != null) {
                    row.put("exact_parity", parity.exactParity)
                        .put("paragraphs_parity", parity.paragraphsParity)
                        .put("flat_text_parity", parity.flatTextParity)
                        .put("candidate_rejected", parity.candidateRejected)
                        .put("verdict", parity.verdict)
                }
                emit(row)
            }
        }

        val finalParity = checkNotNull(candidateParity) { "count=$count missing candidate parity" }
        val rejected = finalParity.candidateRejected
        val timingWinEligible = !rejected

        val pairedObj = JSONObject()
            .put("pairs", pairs)
            .put("timing_win_eligible", timingWinEligible)
            .put("pdfium_minus_pdfbox_complete_ms", doubleStats(pdfiumRuns.zip(pdfboxRuns) { c, r -> c.completeMs - r.completeMs }))
            .put("pdfium_minus_pdfbox_first_range_ms", doubleStats(pdfiumRuns.zip(pdfboxRuns) { c, r -> c.firstRangeMs - r.firstRangeMs }))
            .put("pdfium_minus_pdfbox_pss_peak_kb", longStats(pdfiumRuns.zip(pdfboxRuns) { c, r -> c.pssPeakKb - r.pssPeakKb }))

        if (timingWinEligible) {
            pairedObj
                .put("timing_claim", "eligible")
                .put("pdfium_valid_complete_wins", pdfiumRuns.zip(pdfboxRuns).count { (c, r) -> c.completeMs < r.completeMs })
                .put("pdfium_valid_first_range_wins", pdfiumRuns.zip(pdfboxRuns).count { (c, r) -> c.firstRangeMs < r.firstRangeMs })
                .put("speedup_complete_x", doubleStats(pdfiumRuns.zip(pdfboxRuns) { c, r -> safeRatio(r.completeMs, c.completeMs) }))
                .put("speedup_first_range_x", doubleStats(pdfiumRuns.zip(pdfboxRuns) { c, r -> safeRatio(r.firstRangeMs, c.firstRangeMs) }))
        } else {
            pairedObj
                .put("timing_claim", "suppressed_due_to_rejection")
                .put("pdfium_valid_complete_wins", 0)
                .put("pdfium_valid_first_range_wins", 0)
                .put("speedup_complete_x", JSONObject.NULL)
                .put("speedup_first_range_x", JSONObject.NULL)
        }

        emit(
            baseMeta("workload_summary")
                .put("count", count)
                .put("ranges", expectedRangeCount(count))
                .put("pairs", pairs)
                .put("warmups", warmups)
                .put("parity", finalParity.toJson())
                .put("candidate_rejected", rejected)
                .put("timing_win_eligible", timingWinEligible)
                .put("verdict", finalParity.verdict)
                .put("rejection_reasons", JSONArray(finalParity.rejectionReasons))
                .put("pdfbox", summarizeRuns(pdfboxRuns))
                .put("pdfium", summarizeRuns(pdfiumRuns))
                .put("paired", pairedObj)
        )
    }

    private suspend fun measureExtraction(source: File, side: String): ExtractionResult = coroutineScope {
        val pssStartKb = withContext(Dispatchers.Default) { Debug.getPss() }
        val pssPeak = AtomicLong(pssStartKb)
        val duringSamples = AtomicInteger(0)
        val sampler = launch(Dispatchers.Default) {
            delay(PSS_FIRST_DELAY_MS)
            while (true) {
                updateMax(pssPeak, Debug.getPss())
                duringSamples.incrementAndGet()
                delay(PSS_INTERVAL_MS)
            }
        }

        val startNs = System.nanoTime()
        var openEndNs = 0L
        var firstRangeEndNs = 0L
        var extractEndNs = 0L
        var closeEndNs = 0L
        var pageCount = 0
        var ranges = 0
        var title: String? = null
        var author: String? = null
        val pages = ArrayList<String>()

        try {
            val book = if (side == SIDE_PDFBOX) {
                openPdfBook(source, context)
            } else {
                PdfiumBook(source, context)
            }
            openEndNs = System.nanoTime()
            try {
                pageCount = book.pageCount
                title = book.title
                author = book.author
                var first = 1
                while (first <= pageCount) {
                    val last = minOf(first + PdfStructure.PAGES_PER_CHAPTER - 1, pageCount)
                    val chunk = book.pagesText(first, last)
                    check(chunk.size == last - first + 1) {
                        "$side range $first..$last returned ${chunk.size} pages"
                    }
                    pages.addAll(chunk)
                    ranges++
                    if (ranges == 1) firstRangeEndNs = System.nanoTime()
                    first = last + 1
                }
                extractEndNs = System.nanoTime()
            } finally {
                book.close()
                closeEndNs = System.nanoTime()
            }
        } finally {
            sampler.cancelAndJoin()
        }

        val pssEndKb = withContext(Dispatchers.Default) { Debug.getPss() }
        val finalPeakKb = maxOf(pssPeak.get(), pssEndKb)
        val totalSamples = 2 + duringSamples.get()
        if (ranges == 0) firstRangeEndNs = extractEndNs

        check(
            openEndNs >= startNs &&
                firstRangeEndNs >= openEndNs &&
                extractEndNs >= firstRangeEndNs &&
                closeEndNs >= extractEndNs
        ) {
            "$side out-of-order extraction timestamps"
        }
        check(pssStartKb > 0L && finalPeakKb >= pssStartKb && pssEndKb > 0L && totalSamples >= 2) {
            "$side invalid PSS samples: start=$pssStartKb peak=$finalPeakKb end=$pssEndKb samples=$totalSamples"
        }

        ExtractionResult(
            side = side,
            pageCount = pageCount,
            ranges = ranges,
            title = title,
            author = author,
            pages = pages,
            paragraphsByPage = pages.map(PdfStructure::paragraphs),
            openMs = nanosToMs(openEndNs - startNs),
            firstRangeMs = nanosToMs(firstRangeEndNs - startNs),
            extractMs = nanosToMs(extractEndNs - openEndNs),
            closeMs = nanosToMs(closeEndNs - extractEndNs),
            completeMs = nanosToMs(closeEndNs - startNs),
            pssStartKb = pssStartKb,
            pssPeakKb = finalPeakKb,
            pssEndKb = pssEndKb,
            pssSamples = totalSamples,
            pssDuringSamples = duringSamples.get()
        )
    }

    private fun assertNonEmptyPages(sample: ExtractionResult, expectedPages: Int, label: String) {
        check(expectedPages > 0 && sample.pageCount == expectedPages) {
            "$label expected $expectedPages pages, got ${sample.pageCount}"
        }
        check(sample.pages.size == expectedPages) {
            "$label extracted ${sample.pages.size} pages, expected $expectedPages"
        }
        check(sample.ranges == expectedRangeCount(expectedPages)) {
            "$label expected ${expectedRangeCount(expectedPages)} ranges, got ${sample.ranges}"
        }
        for (i in sample.pages.indices) {
            check(sample.pages[i].isNotBlank()) { "$label page ${i + 1} extracted blank text" }
            check(sample.paragraphsByPage[i].isNotEmpty()) {
                "$label page ${i + 1} produced zero PdfStructure.paragraphs"
            }
        }
    }

    private fun compareToReference(ref: ExtractionResult, cand: ExtractionResult): ParityReport {
        val pageCountParity = ref.pageCount == cand.pageCount && ref.pages.size == cand.pages.size
        val titleParity = ref.title == cand.title
        val authorParity = ref.author == cand.author
        val maxPages = maxOf(ref.pages.size, cand.pages.size)

        var exactMatching = 0
        var exactDiffering = 0
        var firstExactDiff: Int? = null
        var firstExactRef: String? = null
        var firstExactCand: String? = null

        var paraMatching = 0
        var paraDiffering = 0
        var firstParaDiff: Int? = null
        var firstParaRef: String? = null
        var firstParaCand: String? = null

        var firstFlatDiff: Int? = null

        for (index in 0 until maxPages) {
            val pageNo = index + 1
            val refText = ref.pages.getOrNull(index)
            val candText = cand.pages.getOrNull(index)
            if (refText != null && candText != null && refText == candText) {
                exactMatching++
            } else {
                exactDiffering++
                if (firstExactDiff == null) {
                    firstExactDiff = pageNo
                    firstExactRef = refText?.take(PREVIEW_CHARS)
                    firstExactCand = candText?.take(PREVIEW_CHARS)
                }
            }

            val refParas = ref.paragraphsByPage.getOrNull(index)
            val candParas = cand.paragraphsByPage.getOrNull(index)
            if (refParas != null && candParas != null && refParas == candParas) {
                paraMatching++
            } else {
                paraDiffering++
                if (firstParaDiff == null) {
                    firstParaDiff = pageNo
                    firstParaRef = refParas?.joinToString("\n\n")?.take(PREVIEW_CHARS)
                    firstParaCand = candParas?.joinToString("\n\n")?.take(PREVIEW_CHARS)
                }
            }

            val refFlat = refParas?.joinToString(" ")
            val candFlat = candParas?.joinToString(" ")
            if (firstFlatDiff == null && (refFlat == null || candFlat == null || refFlat != candFlat)) {
                firstFlatDiff = pageNo
            }
        }

        val exactParity = pageCountParity && exactDiffering == 0
        val paragraphsParity = pageCountParity && paraDiffering == 0
        val flatTextParity = pageCountParity && firstFlatDiff == null

        val reasons = ArrayList<String>()
        if (!pageCountParity) reasons.add("page_count_mismatch:ref=${ref.pageCount},cand=${cand.pageCount}")
        if (!paragraphsParity) reasons.add("paragraphs_mismatch:first_page=$firstParaDiff,differing=$paraDiffering")
        if (!titleParity) reasons.add("title_mismatch")
        if (!authorParity) reasons.add("author_mismatch")

        return ParityReport(
            pageCountParity = pageCountParity,
            titleParity = titleParity,
            authorParity = authorParity,
            exactParity = exactParity,
            exactMatchingPages = exactMatching,
            exactDifferingPages = exactDiffering,
            firstExactDiffPage = firstExactDiff,
            firstExactDiffRefPreview = firstExactRef,
            firstExactDiffCandPreview = firstExactCand,
            paragraphsParity = paragraphsParity,
            paragraphsMatchingPages = paraMatching,
            paragraphsDifferingPages = paraDiffering,
            firstParagraphsDiffPage = firstParaDiff,
            firstParagraphsDiffRefPreview = firstParaRef,
            firstParagraphsDiffCandPreview = firstParaCand,
            flatTextParity = flatTextParity,
            firstFlatDiffPage = firstFlatDiff,
            refParagraphCount = ref.totalParagraphs,
            candParagraphCount = cand.totalParagraphs,
            refCharCount = ref.totalChars,
            candCharCount = cand.totalChars,
            rejectionReasons = reasons
        )
    }

    private fun summarizeRuns(runs: List<ExtractionResult>): JSONObject = JSONObject()
        .put("open_ms", doubleStats(runs.map { it.openMs }))
        .put("first_range_ms", doubleStats(runs.map { it.firstRangeMs }))
        .put("extract_ms", doubleStats(runs.map { it.extractMs }))
        .put("close_ms", doubleStats(runs.map { it.closeMs }))
        .put("complete_ms", doubleStats(runs.map { it.completeMs }))
        .put("pss_start_kb", longStats(runs.map { it.pssStartKb }))
        .put("pss_peak_kb", longStats(runs.map { it.pssPeakKb }))
        .put("pss_end_kb", longStats(runs.map { it.pssEndKb }))
        .put("pss_delta_peak_kb", longStats(runs.map { it.pssPeakKb - it.pssStartKb }))

    private fun baseMeta(recordType: String): JSONObject {
        val is64Bit = Process.is64Bit()
        return JSONObject()
            .put("benchmark", BENCHMARK_NAME)
            .put("record_type", recordType)
            .put("process_bits", if (is64Bit) 64 else 32)
            .put("is_64_bit", is64Bit)
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
            .put("sdk_int", Build.VERSION.SDK_INT)
    }

    private fun emit(payload: JSONObject) {
        runner.sendStatus(0, Bundle().apply {
            putString(STATUS_KEY, payload.toString())
        })
    }

    private fun copyAsset(dir: File, assetPath: String, fileName: String): File {
        val target = File(dir, fileName)
        runner.context.assets.open(assetPath).use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
        return target
    }

    private fun captureOpenError(opener: () -> PdfBook): Exception? = try {
        opener().use { }
        null
    } catch (e: Exception) {
        e
    }

    private fun parseCounts(args: Bundle): List<Int> {
        val raw = args.getString("counts") ?: args.getString("count") ?: DEFAULT_COUNTS
        val counts = raw.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toInt() }
        require(counts.isNotEmpty() && counts.all { it > 0 }) {
            "Expected positive integer counts, got '$raw'"
        }
        return counts
    }

    private fun expectedRangeCount(pages: Int): Int =
        1 + (pages - 1) / PdfStructure.PAGES_PER_CHAPTER

    private fun nanosToMs(nanos: Long): Double = nanos / 1_000_000.0

    private fun finite(value: Double): Double {
        check(value.isFinite()) { "Non-finite metric value: $value" }
        return value
    }

    private fun safeRatio(numerator: Double, denominator: Double): Double =
        if (denominator > 0.0) finite(numerator / denominator) else 0.0

    private fun doubleStats(values: List<Double>): JSONObject {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        return JSONObject()
            .put("median", finite(median))
            .put("min", finite(sorted.first()))
            .put("max", finite(sorted.last()))
    }

    private fun longStats(values: List<Long>): JSONObject {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid].toDouble() else (sorted[mid - 1] + sorted[mid]) / 2.0
        return JSONObject()
            .put("median", finite(median))
            .put("min", sorted.first())
            .put("max", sorted.last())
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val prev = target.get()
            if (value <= prev) return
            if (target.compareAndSet(prev, value)) return
        }
    }

    /**
     * Benchmark-only [PdfBook] adapter over `io.legere:pdfiumandroid:1.0.20`.
     * Uses `openPage` + `openTextPage` + `textPageGetTextLegacy` because in 1.0.20
     * `PdfDocument.openTextPages` wraps `FPDF_PAGE` pointers and `textPageGetText`
     * writes into a `count`-short stack VLA without room for `FPDFText_GetText`'s NUL.
     */
    private class PdfiumBook(
        file: File,
        appContext: Context?
    ) : PdfBook {
        private val document: PdfDocument
        override val pageCount: Int
        override val title: String?
        override val author: String?
        private var closed = false

        init {
            checkPdfSize(file.length())?.let { throw IOException(it) }
            val core = PdfiumCore(appContext)
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val doc = try {
                core.newDocument(pfd)
            } catch (t: Throwable) {
                try {
                    pfd.close()
                } catch (_: Exception) {
                }
                throw t
            }
            val loadedPageCount: Int
            val loadedTitle: String?
            val loadedAuthor: String?
            try {
                loadedPageCount = doc.getPageCount()
                val meta = doc.getDocumentMeta()
                loadedTitle = meta.title?.takeIf { it.isNotBlank() }
                loadedAuthor = meta.author?.takeIf { it.isNotBlank() }
            } catch (t: Throwable) {
                try {
                    doc.close()
                } catch (_: Exception) {
                }
                throw t
            }
            document = doc
            pageCount = loadedPageCount
            title = loadedTitle
            author = loadedAuthor
        }

        override fun pageText(page: Int): String {
            require(page in 1..pageCount) { "page $page out of $pageCount" }
            return document.openPage(page - 1).use { pdfPage ->
                pdfPage.openTextPage().use { textPage ->
                    val count = textPage.textPageCountChars()
                    if (count <= 0) {
                        ""
                    } else {
                        val raw = textPage.textPageGetTextLegacy(0, count)
                            ?: throw IOException("PDFium textPageGetTextLegacy returned null on page $page")
                        raw.trim()
                    }
                }
            }
        }

        override fun pagesText(first: Int, last: Int): List<String> {
            require(first in 1..last && last <= pageCount) { "pages $first..$last out of $pageCount" }
            val out = ArrayList<String>(last - first + 1)
            for (page in first..last) out.add(pageText(page))
            return out
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                document.close()
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        private const val STATUS_KEY = "pdfiumMeasurements"
        private const val BENCHMARK_NAME = "pdfium"
        private const val SIDE_PDFBOX = "pdfbox"
        private const val SIDE_PDFIUM = "pdfium"
        private const val DEFAULT_COUNTS = "20,100"
        private const val DEFAULT_PAIRS = 5
        private const val DEFAULT_WARMUPS = 1
        private const val PSS_FIRST_DELAY_MS = 5L
        private const val PSS_INTERVAL_MS = 25L
        private const val PREVIEW_CHARS = 160
        private const val VERDICT_REJECTED = "rejected"
        private const val VERDICT_ACCEPTED_NORMALIZED = "accepted_normalized_only"
        private const val VERDICT_ACCEPTED_EXACT = "accepted_exact"
        private const val LOCKED_FIXTURE_ASSET = "p9/locked.pdf"
        private val READABLE_FIXTURES = listOf(
            "plain" to "p9/plain.pdf",
            "owner" to "p9/owner.pdf",
            "pdf-golden" to "p10/pdf-golden.pdf"
        )
    }
}
