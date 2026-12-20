package app.auloud.player.ingest

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class StructuredEpub(
    val bookId: String,
    val book: EpubBook,
    val structure: StructureResult
)

internal suspend fun lazyEpub(
    file: File,
    onFirst: (IngestChapter) -> Unit
): StructuredEpub = lazyEpub(file, onFirst) {}

internal suspend fun lazyEpub(
    file: File,
    onFirst: (IngestChapter) -> Unit,
    onReadEntry: (String) -> Unit
): StructuredEpub {
    val book = EpubContainerReader.read(file).getOrThrow()
    val bookId = DeviceBookIds.idForSha256(book.sha256Hex)
    val parseDrops = ArrayList<String>(book.warnings.size)
    parseDrops.addAll(book.warnings)
    val cleanDrops = ArrayList<String>()
    val mergeDrops = ArrayList<String>()
    val merged = ArrayList<RawIngestChapter>()
    val pending = ArrayList<RawIngestChapter>()
    var firstEmitted = false

    SpineReader(file).use { spines ->
        for ((pos, doc) in book.spine.withIndex()) {
            currentCoroutineContext().ensureActive()
            val raw = EpubStructurePipeline.processDocument(doc, parseDrops, cleanDrops) { entry ->
                onReadEntry(entry)
                spines.read(entry)
            }
            if (raw != null) {
                if (StructureCleaner.chapterWordCount(raw.blocks) < StructureCleaner.TINY_CHAPTER_WORDS) {
                    pending.add(raw)
                } else if (pending.isEmpty()) {
                    merged.add(raw)
                } else {
                    val combined = StructureCleaner.mergeTiny(pending + raw, mergeDrops)
                    merged.add(combined.single())
                    pending.clear()
                }
            }
            if (!firstEmitted) {
                if (merged.size >= 2) {
                    firstEmitted = true
                    onFirst(StructureCleaner.assemble(listOf(merged[0])).single())
                } else if (!hasCandidateContentAfter(book.spine, pos)) {
                    flushPending(merged, pending, mergeDrops)
                    if (merged.isNotEmpty()) {
                        firstEmitted = true
                        onFirst(StructureCleaner.assemble(listOf(merged[0])).single())
                    }
                }
            }
        }
    }

    flushPending(merged, pending, mergeDrops)
    val chapters = StructureCleaner.assemble(merged)

    val allDrops = ArrayList<String>(parseDrops.size + cleanDrops.size + mergeDrops.size)
    allDrops.addAll(parseDrops)
    allDrops.addAll(cleanDrops)
    allDrops.addAll(mergeDrops)

    return StructuredEpub(
        bookId = bookId,
        book = book,
        structure = StructureResult(chapters = chapters, drops = allDrops)
    )
}

internal suspend fun eagerEpub(file: File): StructuredEpub {
    val book = EpubContainerReader.read(file).getOrThrow()
    val bookId = DeviceBookIds.idForSha256(book.sha256Hex)
    val structure = SpineReader(file).use { spines ->
        EpubStructurePipeline.ingest(file, book) { _, entry -> spines.read(entry) }
    }
    return StructuredEpub(bookId = bookId, book = book, structure = structure)
}

private fun flushPending(
    merged: MutableList<RawIngestChapter>,
    pending: MutableList<RawIngestChapter>,
    mergeDrops: MutableList<String>
) {
    if (pending.isEmpty()) return
    if (merged.isNotEmpty()) {
        val last = merged.removeAt(merged.size - 1)
        val combined = StructureCleaner.mergeTiny(listOf(last) + pending, mergeDrops)
        merged.add(combined.single())
    } else {
        merged.addAll(StructureCleaner.mergeTiny(pending, mergeDrops))
    }
    pending.clear()
}

private fun hasCandidateContentAfter(spine: List<EpubSpineDocument>, pos: Int): Boolean {
    for (index in (pos + 1) until spine.size) {
        val doc = spine[index]
        if (doc.isLinear && !doc.isNav) return true
    }
    return false
}
