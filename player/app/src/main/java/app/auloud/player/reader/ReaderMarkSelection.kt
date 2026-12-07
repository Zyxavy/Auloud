package app.auloud.player.reader

import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Sentence
import app.auloud.player.data.ReaderMark
import java.security.MessageDigest

internal data class MarkPoint(val sid: Int, val start: Int, val end: Int)

internal fun createReaderMark(
    bookId: String,
    chapterIndex: Int,
    sentences: List<Sentence>,
    from: MarkPoint,
    to: MarkPoint,
    highlight: Boolean
): ReaderMark? {
    val points = listOf(from, to).sortedWith(compareBy(MarkPoint::sid, MarkPoint::start))
    val start = points.first()
    val end = points.last()
    val quote = markText(sentences, start.sid, start.start, end.sid, end.end) ?: return null
    return ReaderMark(
        bookId = bookId,
        chapterIndex = chapterIndex,
        startSid = start.sid,
        startOffset = start.start,
        endSid = end.sid,
        endOffset = end.end,
        highlight = highlight,
        preview = quote.take(160),
        textHash = textHash(quote)
    )
}

internal fun ReaderMark.matchesText(sentences: List<Sentence>): Boolean =
    markText(sentences, startSid, startOffset, endSid, endOffset)?.let(::textHash) == textHash

internal fun ReaderMark.isForChapter(chapter: ChapterText?): Boolean = chapter?.chapter == chapterIndex + 1

internal fun markRangeInParagraph(mark: ReaderMark, paragraph: ParagraphLayout): IntRange? {
    val ranges = paragraph.sentences
    val first = ranges.firstOrNull { it.sid in mark.startSid..mark.endSid } ?: return null
    val last = ranges.last { it.sid in mark.startSid..mark.endSid }
    val start = first.start + (if (first.sid == mark.startSid) mark.startOffset else 0)
    val end = if (last.sid == mark.endSid) last.start + mark.endOffset else last.end
    return start.coerceIn(first.start, first.end) until end.coerceIn(last.start, last.end)
}

private fun markText(sentences: List<Sentence>, startSid: Int, start: Int, endSid: Int, end: Int): String? {
    val firstIndex = sentences.binarySearchBy(startSid, selector = Sentence::sid)
    val lastIndex = sentences.binarySearchBy(endSid, selector = Sentence::sid)
    if (firstIndex < 0 || lastIndex < firstIndex) return null
    val first = sentences[firstIndex]
    val last = sentences[lastIndex]
    if (start !in first.text.indices || end !in 1..last.text.length) return null
    if (firstIndex == lastIndex && start >= end) return null
    return sentences.subList(firstIndex, lastIndex + 1).joinToString(" ") {
        it.text.substring(if (it.sid == startSid) start else 0, if (it.sid == endSid) end else it.text.length)
    }.takeIf { it.isNotBlank() }
}

private fun textHash(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
