package app.auloud.player.ingest

import kotlinx.coroutines.yield

/**
 * PDF1: PDF pages into chapters for the shared import tail.
 *
 * Fixed 20-page ranges, mirroring Scribe's fallback (`extract/pdf.py`
 * `FIXED_CHAPTER_PAGES`; outline and heading splits stay a follow-up).
 * Each range becomes one [RawIngestChapter] titled `Pages X–Y`; page
 * text splits into paragraphs on blank lines (no spans on device).
 * Fully empty ranges are skipped. Output feeds
 * [StructureCleaner.assemble] directly (20-page chunks are never tiny,
 * so no merge pass); sentence split plus dialogue tagging stay in the
 * pipeline's shared per-chapter loop.
 *
 * Each paragraph retains its source page. Untimed chapters carry sentence
 * page numbers without timed page marks. JVM tests use a fake [PdfBook].
 */
object PdfStructure {

    /** Pages per chapter (Scribe's fallback number). */
    const val PAGES_PER_CHAPTER = 20

    private val paraBreak = Regex("\\R\\s*\\R")
    private val whitespace = Regex("\\s+")

    /**
     * Pages into 20-page chapters. Suspends cooperatively ([yield] per
     * 20-page range, so import cancel lands promptly instead of after
     * the whole book) and reports each finished range through [onRange] (the
     * import screen moves during extraction instead of freezing).
     */
    suspend fun chapters(
        book: PdfBook,
        onRange: suspend (ImportProgress) -> Unit = {}
    ): List<IngestChapter> {
        val totalRanges = (book.pageCount + PAGES_PER_CHAPTER - 1) / PAGES_PER_CHAPTER
        val raw = ArrayList<RawIngestChapter>()
        var first = 1
        var done = 0
        while (first <= book.pageCount) {
            val last = minOf(first + PAGES_PER_CHAPTER - 1, book.pageCount)
            val blocks = ArrayList<IngestBlock>()
            yield()
            for ((offset, pageText) in book.pagesText(first, last).withIndex()) {
                for (para in paragraphs(pageText)) {
                    blocks.add(IngestBlock(kind = BLOCK_PARA, text = para, page = first + offset))
                }
            }
            done++
            if (blocks.isNotEmpty()) {
                raw.add(
                    RawIngestChapter(
                        href = "pages-$first-$last",
                        title = "Pages $first–$last",
                        blocks = blocks
                    )
                )
            }
            onRange(
                ImportProgress(
                    chapterIndex = done,
                    chaptersDone = done,
                    totalChapters = totalRanges,
                    chapterTitle = "Pages $first–$last"
                )
            )
            first = last + 1
        }
        return StructureCleaner.assemble(raw)
    }

    private val label = Regex("""(?i)^chapter\s+(\d{1,4}|[IVXLCDM]+)\b[.:\u2013\u2014 -]*""")
    private val bodyStart = Regex("""\s+(?=In Chapter\b|In this\b|This |We |If |You |When |The \p{Ll})""")
    private val connectors = setOf("and", "of", "the", "for", "to", "in", "with", "a", "on", "or")

    /** Older imports joined the title and body. Only inspect the page opening. */
    internal fun chapterHeading(opening: String): String? {
        val match = label.find(opening) ?: return null
        val tail = opening.drop(match.value.length).take(120)
        if ("..." in tail || label.containsMatchIn(tail)) return null
        val title = tail.split(bodyStart, limit = 2).first().split(' ').take(12)
            .takeWhile { it in connectors || it.firstOrNull()?.isUpperCase() == true }
            .joinToString(" ")
        if (title.isEmpty() && tail.isNotBlank()) return null
        return "Chapter " + match.groupValues[1] + if (title.isEmpty()) "" else " - $title"
    }

    internal fun paragraphs(pageText: String): List<String> {
        // Preserve the title as its own utterance before flattening wrapped lines.
        val lines = pageText.trimStart().lineSequence()
        val first = lines.first().trim()
        val text = if (chapterHeading(first) != null) {
            val second = lines.elementAtOrNull(1)?.trim().orEmpty()
            val includeTitle = label.matches(first) && second.length in 1..90 && !second.endsWith('.')
            val count = if (includeTitle) 2 else 1
            lines.take(count).joinToString(" ") + "\n\n" + lines.drop(count).joinToString("\n")
        } else pageText
        return text
            .split(paraBreak)
            .map { it.replace(whitespace, " ").trim() }
            .filter { it.isNotEmpty() }
    }
}
