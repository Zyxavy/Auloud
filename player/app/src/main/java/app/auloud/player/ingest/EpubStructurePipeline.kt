package app.auloud.player.ingest

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * IN4: structure/cleaning pipeline wiring IN3 to the cleaner (Slice 9).
 *
 * Contract with IN3: the caller goes through [EpubContainerReader.read]
 * first and passes the accepted [EpubBook] in. Spine bytes are fetched
 * with [SpineReader] ONE document at a time (one open archive);
 * parsed DOMs are never held across documents (only cleaned blocks
 * accumulate, which the tiny-merge needs). The seam skips DRM and total
 * size re-checks by design (see [EpubContainerReader] KDoc), so this
 * pipeline must only ever fetch entries from a book `read` accepted.
 *
 * One spine-order pass (parse and clean each document in turn) keeps
 * Scribe's drop order exactly: non-linear skips, unreadable items, parse
 * failures and footnote-strip notices land in drops first (one entry per
 * document, in spine order); cleaning drops ([StructureCleaner]) are held
 * back and appended after every parse drop. Surviving raw chapters then
 * merge ([StructureCleaner.mergeTiny]) and renumber
 * ([StructureCleaner.assemble]).
 *
 * Container-level [EpubBook.warnings] (language, dangling idrefs, TOC
 * notices) are copied first; they predate every per-document entry.
 *
 * The [readBytes] seam defaults to the IN3 reader and exists so JVM
 * tests can inject unreadable entries and synthetic bytes without
 * building archives.
 *
 * API 24 safe: `java.io.File` only. No Android classes, JVM-testable.
 */
object EpubStructurePipeline {

    /**
     * Runs structure and cleaning over [book] from [epubFile].
     *
     * Never throws for content reasons: every per-document problem
     * becomes a drop entry naming the file and the reason. Suspends so
     * [onDocument] can reach a suspend progress sink and cancellation
     * lands between documents.
     */
    suspend fun ingest(
        epubFile: File,
        book: EpubBook,
        onDocument: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        readBytes: (File, String) -> Result<ByteArray> = { file, entry ->
            EpubContainerReader.readSpineBytes(file, entry)
        }
    ): StructureResult {
        val drops = ArrayList<String>()
        drops.addAll(book.warnings)

        // Parse and clean each document in one go so parsed blocks never pile
        // up for the whole book (heap pressure on the tablet). Cleaning drops
        // are held back and appended after every parse drop, which keeps
        // Scribe's drop order.
        val cleanDrops = ArrayList<String>()
        val raw = ArrayList<RawIngestChapter>()
        val total = book.spine.size
        for ((pos, doc) in book.spine.withIndex()) {
            currentCoroutineContext().ensureActive()
            onDocument(pos, total)
            val chapter = processDocument(doc, drops, cleanDrops) { entry ->
                readBytes(epubFile, entry)
            }
            if (chapter != null) raw.add(chapter)
        }
        drops.addAll(cleanDrops)
        onDocument(total, total)
        val merged = StructureCleaner.mergeTiny(raw, drops)
        return StructureResult(chapters = StructureCleaner.assemble(merged), drops = drops)
    }

    internal fun processDocument(
        doc: EpubSpineDocument,
        parseDrops: MutableList<String>,
        cleanDrops: MutableList<String>,
        readBytes: (String) -> Result<ByteArray>
    ): RawIngestChapter? {
        if (!doc.isLinear) {
            parseDrops.add("${doc.href}: skipped non-linear spine item (linear='no')")
            return null
        }
        val bytes = readBytes(doc.href)
        if (bytes.isFailure) {
            val cause = bytes.exceptionOrNull()?.message ?: "unreadable"
            parseDrops.add("${doc.href}: could not read item ($cause)")
            return null
        }
        val parsed = EpubStructureWalker.parseDocument(bytes.getOrThrow(), doc.href)
        if (parsed.isFailure) {
            val cause = parsed.exceptionOrNull()?.message ?: "unparseable"
            parseDrops.add(cause)
            return null
        }
        val body = parsed.getOrThrow()
        if (body.footnoteStrips > 0) {
            parseDrops.add("${doc.href}: stripped ${body.footnoteStrips} footnote marker(s)")
        }
        val input = SpineDocInput(
            href = doc.href,
            tocTitle = doc.tocTitle,
            isNav = doc.isNav,
            hasImages = body.hasImages,
            blocks = body.blocks,
            footnoteStrips = body.footnoteStrips
        )
        return StructureCleaner.cleanDocument(input, cleanDrops)
    }
}
