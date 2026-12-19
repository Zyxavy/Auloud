package app.auloud.player.reader

import app.auloud.player.bundle.Block
import app.auloud.player.tts.StreamTextRange

/**
 * RA4: pure paragraph layout — one block's sentences joined into a single
 * text with precomputed character ranges (the composable applies spans to
 * these ranges, so no offset math happens during composition).
 *
 * Spacing rule (checked against `spec/fixtures/scribe-golden/`): Scribe
 * stores sentence text with its trailing space, so sentences concatenate
 * exactly as stored. A sentence without trailing whitespace (hand-made
 * bundle) gets one inserted space, unless it ends the block or the next
 * sentence already starts with whitespace (Scribe-real split pairs carry
 * the separator on the tag half).
 *
 * Span offsets in the bundle are relative to their own sentence; they are
 * rebased onto the paragraph here and clamped to the sentence range.
 * Unknown styles are dropped (only `italic` and `bold` per the spec).
 *
 * API 24 safe: pure Kotlin.
 */
data class SentenceRange(val sid: Int, val start: Int, val end: Int)

data class ParagraphLayout(
    val text: String,
    val sentences: List<SentenceRange>,
    val italics: List<IntRange>,
    val bolds: List<IntRange>
)

/** Range to highlight for [sid] in one block, null when the sentence is elsewhere. */
fun highlightRangeFor(sentences: List<SentenceRange>, sid: Int?): SentenceRange? {
    if (sid == null) return null
    for (index in 0 until sentences.size) {
        val sentence = sentences[index]
        if (sentence.sid == sid) return sentence
    }
    return null
}

internal inline fun <T> resolveSpokenHighlight(
    sentence: SentenceRange,
    word: StreamTextRange?,
    onRange: (start: Int, end: Int) -> T
): T {
    return if (word != null && sentence.sid == word.sid &&
        word.start >= 0 && word.end > word.start && word.end <= sentence.end - sentence.start
    ) {
        onRange(sentence.start + word.start, sentence.start + word.end)
    } else {
        onRange(sentence.start, sentence.end)
    }
}

fun layoutParagraph(block: Block): ParagraphLayout {
    val text = StringBuilder()
    val sentences = ArrayList<SentenceRange>(block.sentences.size)
    val italics = ArrayList<IntRange>()
    val bolds = ArrayList<IntRange>()
    block.sentences.forEachIndexed { index, sentence ->
        val start = text.length
        text.append(sentence.text)
        // Trimmed-source fallback: keep words apart without touching
        // Scribe output (which already carries its trailing space).
        if (index < block.sentences.size - 1 &&
            sentence.text.isNotEmpty() &&
            !sentence.text.last().isWhitespace()
        ) {
            val next = block.sentences[index + 1].text
            if (next.isEmpty() || !next.first().isWhitespace()) {
                text.append(' ')
            }
        }
        val end = text.length
        sentences.add(SentenceRange(sentence.sid, start, end))
        sentence.spans.forEach { span ->
            val from = (start + span.start).coerceIn(start, end)
            val to = (start + span.end).coerceIn(from, end)
            if (to <= from) return@forEach
            when (span.style) {
                "italic" -> italics.add(from until to)
                "bold" -> bolds.add(from until to)
                else -> Unit
            }
        }
    }
    return ParagraphLayout(text.toString(), sentences, italics, bolds)
}
