// SPDX-License-Identifier: Apache-2.0
package app.auloud.player.ingest

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

internal object RustSegmenterBridge {
    @Volatile
    private var loaded: String? = null

    @Synchronized
    fun load(spec: String) {
        if (loaded == spec) return
        if ('/' in spec) {
            System.load(spec)
        } else {
            System.loadLibrary(spec)
        }
        val abi = abiVersion()
        check(abi == EXPECTED_ABI_VERSION) {
            "Unexpected P10 Rust ABI version $abi (expected $EXPECTED_ABI_VERSION)"
        }
        loaded = spec
    }

    external fun abiVersion(): Int
    external fun segmentUtf16(text: String): IntArray?

    private const val EXPECTED_ABI_VERSION = 1
}

class RustSegmentationTest {

    private data class SegCase(
        val id: String,
        val group: String,
        val text: String,
        val spans: List<IngestSpan> = emptyList()
    )

    private data class TimingRow(
        val pair: Int,
        val side: String,
        val elapsedNs: Long,
        val cpuNs: Long,
        val artBytes: Long,
        val sentences: Int,
        val checksum: Long
    )

    @Test
    fun compareSegmentationAndBenchmark() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val libSpec = args.getString("rustSegLib")?.trim()
        assumeTrue(
            "Opt-in P10 Rust segmentation check; pass -e rustSegLib <path-or-name>",
            !libSpec.isNullOrEmpty()
        )
        val loops = args.getString("loops", "5").toInt()
        val warmup = args.getString("warmup", "1").toInt()
        require(loops > 0 && warmup >= 0) { "loops must be > 0 and warmup >= 0" }

        RustSegmenterBridge.load(libSpec!!)

        fun emit(payload: JSONObject) {
            runner.sendStatus(0, Bundle().apply {
                putString(STATUS_KEY, payload.toString())
            })
        }

        val parityCases = buildParityCases()
        val mismatches = ArrayList<JSONObject>()

        for (case in parityCases) {
            val mismatch = checkExactParity(case)
            if (mismatch != null) {
                mismatches.add(mismatch)
                emit(mismatch)
            }
        }

        if (mismatches.isNotEmpty()) {
            val summary = JSONObject()
                .put("type", "summary")
                .put("parity", false)
                .put("cases_checked", parityCases.size)
                .put("mismatches", mismatches.size)
                .put("pairs_run", 0)
            emit(summary)
            val ids = mismatches.take(5).joinToString(", ") { it.getString("case_id") }
            fail(
                "P10 Rust segmentation parity failed: ${mismatches.size}/${parityCases.size} " +
                    "cases mismatched ($ids); timed pairs skipped"
            )
        }

        val benchmarkCorpus = buildBenchmarkCorpus(parityCases)
        repeat(warmup) {
            runKotlinWorkload(benchmarkCorpus, loops)
            runRustWorkload(benchmarkCorpus, loops)
        }

        val rows = ArrayList<TimingRow>(PAIR_COUNT * 2)
        for (pair in 0 until PAIR_COUNT) {
            val order = if (pair % 2 == 0) listOf("kotlin", "rust") else listOf("rust", "kotlin")
            val pairResults = HashMap<String, TimingRow>(2)
            for (side in order) {
                val beforeAlloc = allocatedBytes()
                val startNs = SystemClock.elapsedRealtimeNanos()
                val cpuStartNs = Debug.threadCpuTimeNanos()
                val (sentences, checksum) = if (side == "kotlin") {
                    runKotlinWorkload(benchmarkCorpus, loops)
                } else {
                    runRustWorkload(benchmarkCorpus, loops)
                }
                val cpuNs = Debug.threadCpuTimeNanos() - cpuStartNs
                val elapsedNs = SystemClock.elapsedRealtimeNanos() - startNs
                val artBytes = allocatedBytes() - beforeAlloc
                val row = TimingRow(
                    pair = pair,
                    side = side,
                    elapsedNs = elapsedNs,
                    cpuNs = cpuNs,
                    artBytes = artBytes,
                    sentences = sentences,
                    checksum = checksum
                )
                rows.add(row)
                pairResults[side] = row
                emit(
                    JSONObject()
                        .put("type", "pair")
                        .put("pair", pair)
                        .put("side", side)
                        .put("paragraphs", benchmarkCorpus.size)
                        .put("loops", loops)
                        .put("sentences", sentences)
                        .put("checksum", checksum)
                        .put("elapsed_ns", elapsedNs)
                        .put("cpu_ns", cpuNs)
                        .put("art_bytes", artBytes)
                )
            }
            val kt = pairResults.getValue("kotlin")
            val rs = pairResults.getValue("rust")
            check(kt.sentences == rs.sentences && kt.checksum == rs.checksum) {
                "Work mismatch in pair $pair: kotlin=(${kt.sentences}, ${kt.checksum}) " +
                    "rust=(${rs.sentences}, ${rs.checksum})"
            }
        }

        val kotlinRows = rows.filter { it.side == "kotlin" }
        val rustRows = rows.filter { it.side == "rust" }
        emit(
            JSONObject()
                .put("type", "summary")
                .put("parity", true)
                .put("cases_checked", parityCases.size)
                .put("mismatches", 0)
                .put("pairs_run", PAIR_COUNT)
                .put("paragraphs_per_loop", benchmarkCorpus.size)
                .put("loops", loops)
                .put("kotlin_elapsed_ns", stats(kotlinRows.map { it.elapsedNs }))
                .put("rust_elapsed_ns", stats(rustRows.map { it.elapsedNs }))
                .put("kotlin_cpu_ns", stats(kotlinRows.map { it.cpuNs }))
                .put("rust_cpu_ns", stats(rustRows.map { it.cpuNs }))
                .put("kotlin_art_bytes", stats(kotlinRows.map { it.artBytes }))
                .put("rust_art_bytes", stats(rustRows.map { it.artBytes }))
        )
    }

    private fun checkExactParity(case: SegCase): JSONObject? {
        val kotlinSentences = SentenceSplitter.splitParagraph(case.text, case.spans)
        val kotlinBounds = sentencesToBounds(kotlinSentences)
        val rustBounds = RustSegmenterBridge.segmentUtf16(case.text)
            ?: return mismatchRow(
                case = case,
                reason = "native_null",
                kotlinBounds = kotlinBounds,
                rustBounds = emptyList(),
                kotlinTexts = kotlinSentences.map { it.text },
                rustTexts = emptyList()
            )

        val rustBoundsList = rustBounds.toList()
        if (!validBounds(rustBoundsList, case.text.length)) {
            return mismatchRow(
                case = case,
                reason = "invalid_bounds",
                kotlinBounds = kotlinBounds,
                rustBounds = rustBoundsList,
                kotlinTexts = kotlinSentences.map { it.text },
                rustTexts = emptyList()
            )
        }

        val rustSentences = buildRustSentences(case.text, case.spans, rustBounds)
        val kotlinTexts = kotlinSentences.map { it.text }
        val rustTexts = rustSentences.map { it.text }

        if (rustSentences.isNotEmpty() && rustTexts.joinToString("") != case.text) {
            return mismatchRow(case, "round_trip", kotlinBounds, rustBoundsList, kotlinTexts, rustTexts)
        }
        if (kotlinBounds != rustBoundsList || kotlinTexts != rustTexts) {
            return mismatchRow(case, "bounds_or_text", kotlinBounds, rustBoundsList, kotlinTexts, rustTexts)
        }
        if (kotlinSentences != rustSentences) {
            return mismatchRow(case, "spans_or_sid", kotlinBounds, rustBoundsList, kotlinTexts, rustTexts)
        }
        return null
    }

    private fun runKotlinWorkload(corpus: List<String>, loops: Int): Pair<Int, Long> {
        var sentences = 0
        var checksum = 0L
        repeat(loops) {
            for (text in corpus) {
                val out = SentenceSplitter.splitParagraph(text)
                sentences += out.size
                var offset = 0
                for (sent in out) {
                    offset += sent.text.length
                    checksum = checksum * 31L + offset.toLong()
                }
            }
        }
        return Pair(sentences, checksum)
    }

    private fun runRustWorkload(corpus: List<String>, loops: Int): Pair<Int, Long> {
        var sentences = 0
        var checksum = 0L
        repeat(loops) {
            for (text in corpus) {
                val bounds = checkNotNull(RustSegmenterBridge.segmentUtf16(text)) {
                    "Rust segmenter returned null during timed run"
                }
                val out = buildRustSentences(text, emptyList(), bounds)
                sentences += out.size
                var offset = 0
                for (sent in out) {
                    offset += sent.text.length
                    checksum = checksum * 31L + offset.toLong()
                }
            }
        }
        return Pair(sentences, checksum)
    }

    private fun sentencesToBounds(sentences: List<IngestSentence>): List<Int> {
        if (sentences.isEmpty()) return emptyList()
        val bounds = ArrayList<Int>(sentences.size + 1)
        var offset = 0
        bounds.add(0)
        for (sent in sentences) {
            offset += sent.text.length
            bounds.add(offset)
        }
        return bounds
    }

    private fun validBounds(bounds: List<Int>, textLen: Int): Boolean {
        if (bounds.isEmpty()) return true
        if (bounds.size < 2 || bounds.first() != 0 || bounds.last() != textLen) return false
        for (pos in 1 until bounds.size) {
            if (bounds[pos] <= bounds[pos - 1]) return false
        }
        return true
    }

    private fun buildRustSentences(
        text: String,
        spans: List<IngestSpan>,
        bounds: IntArray
    ): List<IngestSentence> {
        if (bounds.size < 2) return emptyList()
        val out = ArrayList<IngestSentence>(bounds.size - 1)
        for (pos in 0 until bounds.size - 1) {
            val low = bounds[pos]
            val high = bounds[pos + 1]
            out.add(
                IngestSentence(
                    sid = pos + 1,
                    text = text.substring(low, high),
                    spans = rebaseSpans(spans, low, high)
                )
            )
        }
        return out
    }

    private fun rebaseSpans(spans: List<IngestSpan>, low: Int, high: Int): List<IngestSpan> {
        if (spans.isEmpty()) return emptyList()
        val rebased = ArrayList<IngestSpan>()
        for (span in spans) {
            val start = maxOf(span.start, low)
            val end = minOf(span.end, high)
            if (start < end) {
                rebased.add(IngestSpan(start = start - low, end = end - low, style = span.style))
            }
        }
        return rebased
    }

    private fun mismatchRow(
        case: SegCase,
        reason: String,
        kotlinBounds: List<Int>,
        rustBounds: List<Int>,
        kotlinTexts: List<String>,
        rustTexts: List<String>
    ): JSONObject = JSONObject()
        .put("type", "mismatch")
        .put("case_id", case.id)
        .put("group", case.group)
        .put("reason", reason)
        .put("input_len_utf16", case.text.length)
        .put("input_preview", case.text.take(120))
        .put("kotlin_bounds", JSONArray(kotlinBounds))
        .put("rust_bounds", JSONArray(rustBounds))
        .put("kotlin_sentences", JSONArray(kotlinTexts))
        .put("rust_sentences", JSONArray(rustTexts))

    private fun stats(values: List<Long>): JSONObject {
        val sorted = values.sorted()
        val median = sorted[sorted.size / 2]
        return JSONObject()
            .put("median", median)
            .put("min", sorted.first())
            .put("max", sorted.last())
    }

    private fun allocatedBytes(): Long =
        Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()

    private fun buildBenchmarkCorpus(parityCases: List<SegCase>): List<String> {
        val corpus = ArrayList<String>(parityCases.size + 100)
        for (case in parityCases) {
            if (case.text.isNotBlank()) corpus.add(case.text)
        }
        for (chapter in 1..20) {
            corpus.add(
                "On day $chapter of the survey, Clara arrived at the northern harbor outside " +
                    "Alderford under cold river mist. The gravel lane beside the canal still held " +
                    "shallow puddles from the previous night, and wooden carts waited near the stone " +
                    "archway for the morning bell. Carrying the brass compass, Clara crossed the yard " +
                    "and opened the main doors before the first ferry reached the lower pier."
            )
            corpus.add(
                "Inside the long hall, timber shelves lined both walls from the entrance steps to " +
                    "the narrow windows overlooking the water. Mr. Holloway checked each manifest " +
                    "carefully, pausing over the dry timber shipment that had traveled upriver from " +
                    "Brampton earlier in the week. Every wooden crate carried a painted route mark."
            )
            corpus.add(
                "\"We should finish checking section $chapter before the afternoon tide turns along " +
                    "the breakwater,\" said Owen from the upper landing. \"The boatmen from Brampton " +
                    "expect the signed receipts once the wagons clear the bridge.\" Clara nodded. " +
                    "\"One. Two. Three. Four.\" They returned to the table."
            )
            corpus.add(
                "Before midday, Dr. Brown and Prof. J. K. Holloway walked down to the eastern dock " +
                    "where St. Mary's bell rang twice. He paid No. $chapter. She waited... Then they " +
                    "checked crates, ropes, etc. A gentle current carried dry reeds past the pilings."
            )
            corpus.add(
                "\u201CWait\u2026\u201D she whispered as the harbor fog thickened. \u201CI am tired. " +
                    "Let us rest.\u201D Then they locked the cedar chest. The dog's collar glinted " +
                    "under the lantern while 'One. Two.' stayed glued together."
            )
        }
        return corpus
    }

    private fun buildParityCases(): List<SegCase> {
        val cases = ArrayList<SegCase>()
        fun add(group: String, id: String, text: String, spans: List<IngestSpan> = emptyList()) {
            cases.add(SegCase(id = id, group = group, text = text, spans = spans))
        }

        add("synthetic", "mr_not_split", "Mr. Smith went home. He slept.")
        add("synthetic", "mrs_dr_st", "Mrs. Jones and Dr. Brown met St. Mary. They talked.")
        add("synthetic", "initials", "J. K. Rowling arrived early. She smiled.")
        add("synthetic", "quoted_abbrev", "\"Dr. Smith is here.\" He smiled.")
        add("synthetic", "quoted_initial", "\"A. B. Smith came.\" She smiled.")
        add("synthetic", "curly_quoted_abbrev", "\u201CMr. Smith went home.\u201D He slept.")
        add("synthetic", "curly_quoted_initial", "\u201CJ. K. Rowling arrived.\u201D She smiled.")
        add("synthetic", "capital_after_eg", "Visit a city, e.g. Paris. Stay overnight.")
        add("synthetic", "capital_after_ie", "He left, i.e. John fled. She stayed.")
        add("synthetic", "numeric_start", "Score: 1. 2020 ENDED.")
        add("synthetic", "eg_abbrev", "He likes fruit, e.g. apples. She left.")
        add("synthetic", "ie_abbrev", "He left, i.e. he fled. She stayed.")
        add("synthetic", "vs_abbrev", "It was Ali vs. Liston. He won.")
        add("synthetic", "final_no", "The answer was No. He left anyway.")
        add("synthetic", "inner_no_number", "He paid No. 12. She watched.")
        add("synthetic", "etc_sentence_end", "He bought apples, pears, etc. She watched.")
        add("synthetic", "ellipsis_merge", "She trailed off... Then she left.")
        add("synthetic", "ellipsis_chain", "He left... She stayed... They met.")
        add("synthetic", "unicode_ellipsis", "He waited\u2026 and waited. Then he left.")
        add("synthetic", "ellipsis_quote_cont", "\"Wait...\" she whispered... and left.")
        add("synthetic", "ellipsis_quote_closed", "He said \"Wait...\" Then he left.")
        add("synthetic", "curly_ellipsis_quote", "\u201CWait\u2026\u201D she sighed. He left.")
        add("synthetic", "short_quote", "He said, \"I am tired. Let us rest.\" Then they slept.")
        add("synthetic", "three_sentence_quote", "\"One. Two. Three.\" They left.")
        add("synthetic", "long_quote_split", "\"One. Two. Three. Four.\" They left.")
        add("synthetic", "unbalanced_quote", "\"Unclosed quote here. It keeps going. And going.")
        add("synthetic", "partial_unbalanced", "\"Hi. Bye.\" She waved. He bought a 5\" nail. It hurt.")
        add("synthetic", "curly_short_quote", "\u201CI am tired. Let us rest.\u201D Then they slept.")
        add("synthetic", "curly_long_quote", "\u201COne. Two. Three. Four.\u201D They left.")
        add("synthetic", "nested_curly", "\u201CShe shouted \u201Cstop. Wait.\u201D loudly. He ran.\u201D")
        add("synthetic", "single_quotes", "'One. Two. Three. Four.' He left.")
        add("synthetic", "apostrophes", "The man's hat fell. The dog's tail wagged. He laughed.")
        add("synthetic", "curly_singles", "\u2018One. Two.\u2019 He left.")
        add("synthetic", "tricky_spacing", "  Leading space.  Double  inside.\tTabbed. Trailing.  ")
        add("synthetic", "newlines", "First sentence.\nSecond on new line.  Third  spaced.")
        add("synthetic", "tabs_and_bare_newline", "Tabs\tinside. New\nlines. Mixed   spacing.")
        add("synthetic", "blank_empty", "")
        add("synthetic", "blank_spaces", "   ")
        add("synthetic", "blank_mixed", "\t \n \u00A0 ")

        val emojiText = "Hi \uD83D\uDE00. Dr. \uD83D\uDE00 Smith ran. \"One \uD83D\uDE00. Two. Three. Four.\" Done."
        add(
            "utf16",
            "surrogate_pairs_with_span",
            emojiText,
            listOf(
                IngestSpan(start = 0, end = emojiText.indexOf("Smith") + 5, style = SPAN_ITALIC),
                IngestSpan(start = emojiText.indexOf("Two"), end = emojiText.length, style = SPAN_BOLD)
            )
        )

        val mapsText = "Anna loved old maps. She kept one."
        add(
            "spans",
            "crossing_and_nested",
            mapsText,
            listOf(
                IngestSpan(start = 0, end = 4, style = SPAN_ITALIC),
                IngestSpan(start = 0, end = 4, style = SPAN_BOLD),
                IngestSpan(start = mapsText.indexOf("maps."), end = mapsText.indexOf("She") + 3, style = SPAN_ITALIC)
            )
        )
        val longQuoteText = "\"One. Two. Three. Four.\" They left."
        add(
            "spans",
            "across_long_quote",
            longQuoteText,
            listOf(IngestSpan(start = 0, end = longQuoteText.indexOf('"', 1) + 1, style = SPAN_ITALIC))
        )

        val scribeCh1 = buildString {
            repeat(6) { idx ->
                if (idx > 0) append(' ')
                append(
                    "The amber lamp glowed softly above the mossy stones by the quiet river bend. " +
                        "A brindled cat dozed on the warm windowsill while rain drummed the shutters. " +
                        "The old ferry crossed the grey water before the church bell rang seven."
                )
            }
        }
        val scribeCh2 = buildString {
            repeat(6) { idx ->
                if (idx > 0) append(' ')
                append(
                    "A brindled cat dozed on the warm windowsill while rain drummed the shutters. " +
                        "Moss crept over the garden wall where the blackbird hid its speckled eggs. " +
                        "The amber lamp glowed softly above the mossy stones by the quiet river bend."
                )
            }
        }
        add("fixture_ingest_parity", "scribe_golden_ch1_b2", scribeCh1)
        add("fixture_ingest_parity", "scribe_golden_ch2_b2", scribeCh2)

        val partialPara = List(25) {
            "The quiet alder fox crosses the mossy hill at dawn."
        }.joinToString(" ")
        add("fixture_ingest_parity", "partial_golden_ch1_b2", partialPara)

        add(
            "fixture_ingest_parity",
            "multivoice_golden_ch1_b1",
            "The amber lamp glowed softly above the quiet river bend."
        )
        add(
            "fixture_ingest_parity",
            "multivoice_golden_ch1_b2",
            "\"We should leave,\" Alice said."
        )

        add(
            "fixture_ingest_parity",
            "epub2_minimal_ch1_b2",
            "The amber lamp glowed softly above the mossy stones by the quiet river bend. " +
                "A brindled cat dozed on the warm windowsill while rain drummed the shutters. " +
                "The old ferry crossed the grey water before the church bell rang seven. " +
                "A kettle sang on the iron stove as evening mist curled over the lane. " +
                "The baker stacked warm loaves while sparrows argued in the thatch. " +
                "A sleepy dog thumped his tail beside the crackling hearth."
        )
        add(
            "fixture_ingest_parity",
            "epub2_minimal_ch1_b3",
            "The mill wheel turned slowly under the green blanket of duckweed. " +
                "A heron stood like a grey statue where the reeds met the pond. " +
                "The postman whistled down the hollow lane with letters tied in string. " +
                "Warm bread cooled on the sill while the garden gate creaked shut. " +
                "The clockmaker polished brass wheels that glinted in the lamplight. " +
                "A hedgehog rustled through dry leaves beneath the old oak bench."
        )
        add(
            "fixture_ingest_parity",
            "epub2_minimal_ch2_b2",
            "The quiet river carried fallen apples past the stone bridge. " +
                "A kingfisher flashed blue and orange above the still pool. " +
                "The ferryman coiled his rope and hung the lantern on its hook. " +
                "Ducks trailed silver wakes across the pale morning water. " +
                "The washerwoman sang as she wrung the linen over the tub. " +
                "Mist rose off the meadow while sheep bells chimed far away."
        )
        add(
            "fixture_ingest_parity",
            "epub2_minimal_ch2_b3",
            "Dawn gilded the church spire as swallows stitched the pink sky. " +
                "The blacksmith pumped the bellows till the coals bloomed red. " +
                "A cart rattled over cobbles with churns of fresh milk. " +
                "The school bell rang and children raced across the green. " +
                "Rooks wheeled above the elms, calling through the cold air. " +
                "The tailor chalked a fine line down a length of grey wool."
        )

        add("fixture_dialogue", "mixed-straight", "\"We should leave,\" she said.")
        add("fixture_dialogue", "mixed-curly-multisentence", "\u201CI am tired. Let us rest.\u201D Then they slept.")
        add("fixture_dialogue", "two-quotes-open-order", "\u201CI knew it,\u201D he muttered, \u201Clisten well!\u201D")
        add("fixture_dialogue", "singles-no-doubles", "'Hello there.' He left.")
        add("fixture_dialogue", "nested-singles-in-doubles", "He said \"hi 'there' loudly.\" He nodded.")
        add("fixture_dialogue", "apostrophe-in-double-mode", "He thought of Jack\u2019s tale, \u201Cbrave boy,\u201D and smiled.")
        add("fixture_dialogue", "curly-apostrophes", "The man\u2019s hat is here. She left.")
        add("fixture_dialogue", "straight-apostrophes", "The man's hat is here. She left.")
        add("fixture_dialogue", "multisentence-singles-one-quote", "'One. Two. Three. Four. Five.' They all left.")
        add(
            "fixture_dialogue",
            "multisentence-doubles-one-quote",
            "\u201CI thought so! That\u2019s the worst of all! Why, a stupid thing like this might " +
                "spoil the whole plan. Yes, my hat is too noticeable. It looks absurd.\u201D He sighed."
        )
        add("fixture_dialogue", "mixed-spacing-roundtrip", "\"Hello.\"  Double  spaced.  She left.")
        add("fixture_dialogue", "leading-trailing-space-roundtrip", "  Leading space \u201Cquoted words.\u201D  Trailing.  ")
        add("fixture_dialogue", "spacing-tabs-newlines", "Tabs\tinside quotes \"hi there.\" New\nlines. Mixed   spacing.")
        add("fixture_dialogue", "inch-mark-stray", "He bought a 5\" nail. It hurt.")
        add("fixture_dialogue", "intact-pair-with-stray", "\"Hi. Bye.\" She waved. He bought a 5\" nail. It hurt.")
        add(
            "fixture_dialogue",
            "scare-quotes-block12",
            "He had counted them once when he had been lost in dreams. He had come to regard this " +
                "\u201Chideous\u201D dream as an exploit. He was going now for a \u201Crehearsal\u201D " +
                "of his project, and at every step his excitement grew."
        )
        add("fixture_dialogue", "gold-block-8", "\u201CI want to attempt a thing like that,\u201D he thought. \u201CHm, yes, indeed.\u201D")
        add("fixture_dialogue", "gold-block-10", "He shouted as he drove past: \u201CHey there, German hatter\u201D loudly.")
        add("fixture_dialogue", "gold-block-11", "\u201CI knew it,\u201D he muttered. \u201CI thought so! Ruin!\u201D")
        add("fixture_dialogue", "multiparagraph-continuation-p0", "\u201CWe march on through the night with heavy hearts.")
        add("fixture_dialogue", "multiparagraph-continuation-p1", "\u201Cand on until the morning comes.\u201D He sighed.")
        add("fixture_dialogue", "unclosed-single-paragraph", "\"Unclosed quote here. It keeps going.")
        add("fixture_dialogue", "unclosed-multiparagraph-chain-p0", "\u201CWe march on through the night.")
        add("fixture_dialogue", "unclosed-multiparagraph-chain-p1", "\u201Cand on, never stopping.")
        add("fixture_dialogue", "chapter-round-trip-p0", "On a hot evening a young man came out of his garret. He hesitated.")
        add("fixture_dialogue", "chapter-round-trip-p1", "\u201CI want to attempt a thing like that,\u201D he thought. \u201CHm, yes.\u201D")
        add("fixture_dialogue", "chapter-round-trip-p2", "The heat in the street was terrible. He walked on.")

        return cases
    }

    companion object {
        private const val STATUS_KEY = "p10Segmentation"
        private const val PAIR_COUNT = 5
    }
}
