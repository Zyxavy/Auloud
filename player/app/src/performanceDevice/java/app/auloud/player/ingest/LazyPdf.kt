package app.auloud.player.ingest

import android.content.Context
import java.io.File
import kotlinx.coroutines.yield

internal data class StructuredPdf(
    val bookId: String,
    val sha256Hex: String,
    val title: String,
    val author: String?,
    val pageCount: Int,
    val structure: StructureResult
)

internal suspend fun lazyPdf(
    file: File,
    appContext: Context? = null,
    onFirst: (IngestChapter) -> Unit
): StructuredPdf = lazyPdf(file, appContext, onFirst) { _, _ -> }

internal suspend fun lazyPdf(
    file: File,
    appContext: Context? = null,
    onFirst: (IngestChapter) -> Unit,
    onReadRange: (firstPage: Int, lastPage: Int) -> Unit
): StructuredPdf {
    val sha = EpubContainerReader.sha256Hex(file)
    return openPdfBook(file, appContext).use { book ->
        lazyPdfBook(book, sha, file.name, onFirst, onReadRange)
    }
}

internal suspend fun lazyPdfBook(
    book: PdfBook,
    sha256Hex: String,
    displayName: String,
    onFirst: (IngestChapter) -> Unit,
    onReadRange: (firstPage: Int, lastPage: Int) -> Unit = { _, _ -> }
): StructuredPdf {
    val bookId = DeviceBookIds.idForSha256(sha256Hex)
    val title = pdfTitle(book.title, displayName)
    val author = book.author
    val pageCount = book.pageCount
    val chapters = ArrayList<IngestChapter>()
    var first = 1
    while (first <= pageCount) {
        val last = minOf(first + PdfStructure.PAGES_PER_CHAPTER - 1, pageCount)
        val blocks = ArrayList<IngestBlock>()
        yield()
        onReadRange(first, last)
        for ((offset, pageText) in book.pagesText(first, last).withIndex()) {
            for (para in PdfStructure.paragraphs(pageText)) {
                blocks.add(IngestBlock(kind = BLOCK_PARA, text = para, page = first + offset))
            }
        }
        if (blocks.isNotEmpty()) {
            val index = chapters.size + 1
            val chapter = IngestChapter(
                index = index,
                title = "Pages $first\u2013$last",
                href = "pages-$first-$last",
                blocks = blocks.toList(),
                wordCount = StructureCleaner.chapterWordCount(blocks)
            )
            chapters.add(chapter)
            if (index == 1) onFirst(chapter)
        }
        first = last + 1
    }
    return StructuredPdf(
        bookId = bookId,
        sha256Hex = sha256Hex,
        title = title,
        author = author,
        pageCount = pageCount,
        structure = StructureResult(chapters = chapters, drops = emptyList())
    )
}

internal suspend fun eagerPdf(
    file: File,
    appContext: Context? = null,
    onFirst: (IngestChapter) -> Unit = {}
): StructuredPdf {
    val sha = EpubContainerReader.sha256Hex(file)
    val bookId = DeviceBookIds.idForSha256(sha)
    return openPdfBook(file, appContext).use { book ->
        val title = pdfTitle(book.title, file.name)
        val author = book.author
        val pageCount = book.pageCount
        val chapters = PdfStructure.chapters(book)
        chapters.firstOrNull()?.let(onFirst)
        StructuredPdf(
            bookId = bookId,
            sha256Hex = sha,
            title = title,
            author = author,
            pageCount = pageCount,
            structure = StructureResult(chapters = chapters, drops = emptyList())
        )
    }
}

private val PDF_DOC_EXTENSION = Regex("\\.(pdf|epub)$", RegexOption.IGNORE_CASE)

private fun pdfTitle(bookTitle: String?, displayName: String): String =
    bookTitle?.takeIf { it.isNotBlank() }
        ?: displayName.replace(PDF_DOC_EXTENSION, "").ifBlank { displayName }
