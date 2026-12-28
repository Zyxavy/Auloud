package app.auloud.player.reader

import app.auloud.player.bundle.ChapterText
import app.auloud.player.ingest.PdfStructure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class PdfChapter(
    val title: String,
    val index: Int,
    val page: Int,
    val sid: Int
)

private val pageRangeTitle = Regex("""Pages (\d+)[\u2013-](\d+)""")

internal fun pdfChapterHint(entries: List<ChapterEntry>, page: Int): Int? = entries.indexOfFirst {
    val match = pageRangeTitle.matchEntire(it.title) ?: return@indexOfFirst false
    val start = match.groupValues[1].toIntOrNull() ?: return@indexOfFirst false
    val end = match.groupValues[2].toIntOrNull() ?: return@indexOfFirst false
    page in start..end
}.takeIf { it >= 0 }

// PDFBox can emit a footnote before the heading. Only all-caps labels may
// appear inside a sentence, so prose references like "see Chapter 2" do not count.
private val embeddedLabel = Regex("""\bCHAPTER\s+(?:\d{1,4}|[IVXLCDM]+)\b""")

/** Keep only destinations between reads. The manifest remains the playback queue. */
internal suspend fun pdfChapters(count: Int, load: suspend (Int) -> ChapterText?): List<PdfChapter> {
    val headings = mutableListOf<PdfChapter>()
    val seen = mutableSetOf<String>()
    for (index in 0 until count) {
        var previous = -1
        for (sentence in load(index)?.sentencesInOrder().orEmpty()) {
            val page = sentence.page ?: continue
            if (sentence.text.isBlank()) continue
            val opening = sentence.text.trim()
            val label = embeddedLabel.find(opening)
            val title = when {
                label != null -> PdfStructure.chapterHeading(opening.substring(label.range.first))
                    ?: PdfStructure.chapterHeading(label.value)
                page != previous -> PdfStructure.chapterHeading(opening)
                else -> null
            }
            previous = page
            if (title != null && seen.add(title.substringBefore(" - "))) {
                headings.add(PdfChapter(title, index, page, sentence.sid))
            }
        }
    }
    return headings
}

/** Reconstruct wrapped titles using the size and baseline of the printed lines. */
internal fun printedChapterTitle(label: String, glyphs: List<PdfGlyph>): String? {
    val lines = mutableListOf<List<PdfGlyph>>()
    var line = mutableListOf<PdfGlyph>()
    for (glyph in glyphs) {
        if (glyph.text == "\n") {
            if (line.isNotEmpty()) lines.add(line)
            line = mutableListOf()
        } else line.add(glyph)
    }
    if (line.isNotEmpty()) lines.add(line)
    fun List<PdfGlyph>.content() = joinToString("") { it.text }.trim()
    fun List<PdfGlyph>.height() = maxOf { it.bottom - it.top }
    val start = lines.indexOfFirst { it.content().equals(label, ignoreCase = true) }
    if (start < 0) return null
    val first = lines.getOrNull(start + 1) ?: return null
    val size = first.height()
    if (size < lines[start].height() * .9f || size <= 0f) return null
    val title = mutableListOf(first.content())
    for (i in start + 2..minOf(start + 4, lines.lastIndex)) {
        val next = lines[i]
        if (next.height() < size * .86f || next.first().top - lines[i - 1].first().bottom > size * 1.6f) break
        title.add(next.content())
    }
    return title.joinToString(" ").takeIf { it.length in 1..150 }?.let { "$label - $it" }
}

/** Refine only likely heading pages. Keep the imported labels if the original is unavailable. */
internal suspend fun refinePdfChapters(
    candidates: List<PdfChapter>, source: OriginalPdfSource, backend: PdfPageSearchBackend
): List<PdfChapter> = withContext(Dispatchers.IO) {
    if (candidates.isEmpty() || candidates.size > 100) return@withContext candidates
    try {
        backend.open(source).use { document ->
            candidates.map { chapter ->
                ensureActive()
                val glyphs = document.extractPageGlyphs(chapter.page) { ensureActive() }
                val title = printedChapterTitle(chapter.title.substringBefore(" - "), glyphs)
                if (title == null) chapter else chapter.copy(title = title)
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        candidates
    } catch (_: OutOfMemoryError) {
        candidates
    }
}
