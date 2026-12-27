package app.auloud.player.reader

import android.content.SharedPreferences
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val PDF_MARKS_PREFS = "pdf-marks"
// Limit new entries in the editor. A verified merge may exceed this limit.
// Existing marks must remain readable, editable and removable without truncation.
internal const val MAX_PDF_MARKS_PER_BOOK = 500
internal const val MAX_PDF_MARK_NOTE_LENGTH = 2_000
internal const val MAX_PDF_MARK_QUOTE_LENGTH = 160
internal const val MAX_PDF_MARK_CONTEXT_LENGTH = 48
internal const val MAX_PDF_MARK_VISIBLE_PAGES = 4
internal const val MAX_PDF_MARK_PAGE_CACHE = 4

private const val PDF_MARKS_FORMAT_VERSION = 1
private val PDF_MARKS_WHITESPACE = Regex("\\s+")
private val PDF_MARKS_HEX = "0123456789abcdef".toCharArray()

internal data class PdfMarkPaint(
    val boxes: List<Rect>,
    val color: Color
)

internal enum class PdfMarkKind(val wire: String) {
    BOOKMARK("bookmark"),
    HIGHLIGHT("highlight");

    companion object {
        fun fromWire(value: String?): PdfMarkKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Translucent page-overlay colors kept visually distinct from the moving amber
 * speech highlight and blue transient selection in [PdfCanvas].
 */
internal enum class PdfMarkColor(
    val wire: String,
    val label: String,
    val paintColor: Color,
    val swatchColor: Color
) {
    YELLOW("yellow", "Yellow", Color(0x5CEEE04A), Color(0xFFC9A600)),
    GREEN("green", "Green", Color(0x544CAF6A), Color(0xFF2E7D46)),
    BLUE("blue", "Blue", Color(0x544AA3DF), Color(0xFF1F6FA8)),
    PINK("pink", "Pink", Color(0x54E06B88), Color(0xFFB53B5B));

    companion object {
        fun fromWire(value: String?): PdfMarkColor =
            entries.firstOrNull { it.wire == value } ?: YELLOW
    }
}

internal data class PdfMarkAnchor(
    val rangeStart: Int,
    val rangeEnd: Int,
    val quote: String,
    val contextBefore: String,
    val contextAfter: String,
    val quoteHash: String,
    val pageHash: String
)

internal data class PdfMark(
    val id: String,
    val page: Int,
    val kind: PdfMarkKind,
    val color: PdfMarkColor = PdfMarkColor.YELLOW,
    val note: String = "",
    val anchor: PdfMarkAnchor? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

internal enum class PdfMarkResolution {
    UNCHECKED,
    RESOLVED,
    UNRESOLVED,
    RESTRICTED,
    UNAVAILABLE
}

internal sealed interface PdfMarkPageEntry {
    data class Loaded(val selection: PdfSelection) : PdfMarkPageEntry
    data object Unavailable : PdfMarkPageEntry
}

/** Bounded LRU cache of extracted page geometry for mark revalidation. */
internal class PdfMarkPageCache(private val maxEntries: Int = MAX_PDF_MARK_PAGE_CACHE) {
    private val entries = LinkedHashMap<Int, PdfMarkPageEntry>(maxEntries + 1, 0.75f, true)
    var restricted: Boolean = false
        private set

    fun contains(page: Int): Boolean = entries.containsKey(page)

    fun get(page: Int): PdfMarkPageEntry? = entries[page]

    fun cachedPages(): Set<Int> = entries.keys.toSet()

    fun putSelection(page: Int, selection: PdfSelection) {
        if (restricted || page < 1 || maxEntries <= 0) return
        putEntry(page, PdfMarkPageEntry.Loaded(selection))
    }

    fun putUnavailable(page: Int) {
        if (restricted || page < 1 || maxEntries <= 0) return
        putEntry(page, PdfMarkPageEntry.Unavailable)
    }

    fun markRestricted() {
        restricted = true
        entries.clear()
    }

    fun clear() {
        entries.clear()
        restricted = false
    }

    private fun putEntry(page: Int, entry: PdfMarkPageEntry) {
        entries[page] = entry
        while (entries.size > maxEntries) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }
}

internal fun sanitizePdfMarkNote(raw: String): String =
    raw.trim().take(MAX_PDF_MARK_NOTE_LENGTH)

internal fun normalizedBoxes(glyphs: List<PdfGlyph>): List<Rect> {
    if (glyphs.isEmpty()) return emptyList()
    val out = ArrayList<Rect>(glyphs.size)
    for (g in glyphs) {
        if (!g.left.isFinite() || !g.top.isFinite() || !g.right.isFinite() || !g.bottom.isFinite()) {
            continue
        }
        val left = g.left.coerceIn(0f, 1f)
        val top = g.top.coerceIn(0f, 1f)
        val right = g.right.coerceIn(0f, 1f)
        val bottom = g.bottom.coerceIn(0f, 1f)
        if (right > left && bottom > top) {
            out.add(Rect(left, top, right, bottom))
        }
    }
    return out
}

/**
 * Creates a digest-verified highlight anchor from an active [PdfSelection] and inclusive [range].
 * Returns null if the range is out of bounds, blank, or has no valid normalized line boxes.
 */
internal fun createPdfHighlightAnchor(selection: PdfSelection, range: IntRange): PdfMarkAnchor? {
    val pageText = selection.text
    if (pageText.isEmpty() || range.isEmpty()) return null
    if (range.first !in pageText.indices || range.last !in range.first..pageText.lastIndex) {
        return null
    }
    var start = range.first
    var end = range.last
    while (start <= end && pageText[start].isWhitespace()) start++
    while (end >= start && pageText[end].isWhitespace()) end--
    if (start > end) return null

    val boxes = normalizedBoxes(selection.boxes(start..end))
    if (boxes.isEmpty()) return null

    val exactQuote = pageText.substring(start..end)
    val preview = collapseWhitespace(exactQuote).take(MAX_PDF_MARK_QUOTE_LENGTH)
    if (preview.isEmpty()) return null

    val beforeRaw = pageText.substring((start - MAX_PDF_MARK_CONTEXT_LENGTH * 2).coerceAtLeast(0), start)
    val afterRaw = pageText.substring(
        (end + 1).coerceAtMost(pageText.length),
        (end + 1 + MAX_PDF_MARK_CONTEXT_LENGTH * 2).coerceAtMost(pageText.length)
    )
    return PdfMarkAnchor(
        rangeStart = start,
        rangeEnd = end,
        quote = preview,
        contextBefore = collapseWhitespace(beforeRaw).takeLast(MAX_PDF_MARK_CONTEXT_LENGTH),
        contextAfter = collapseWhitespace(afterRaw).take(MAX_PDF_MARK_CONTEXT_LENGTH),
        quoteHash = pdfMarkSha256(exactQuote),
        pageHash = pdfMarkSha256(pageText)
    )
}

/**
 * Revalidates a persisted highlight anchor strictly against [selection] by full-page digest,
 * exact range, and selected-quote digest. Never guesses or searches alternate locations.
 */
internal fun revalidatePdfHighlight(mark: PdfMark, selection: PdfSelection): List<Rect>? {
    if (mark.kind != PdfMarkKind.HIGHLIGHT) return null
    val anchor = mark.anchor ?: return null
    if (anchor.rangeStart < 0 || anchor.rangeEnd < anchor.rangeStart) return null
    if (!isPdfMarkSha256(anchor.quoteHash) || !isPdfMarkSha256(anchor.pageHash)) return null
    val pageText = selection.text
    if (pageText.isEmpty()) return null
    if (pdfMarkSha256(pageText) != anchor.pageHash) return null
    if (anchor.rangeStart !in pageText.indices || anchor.rangeEnd !in anchor.rangeStart..pageText.lastIndex) {
        return null
    }
    val exactQuote = pageText.substring(anchor.rangeStart..anchor.rangeEnd)
    if (pdfMarkSha256(exactQuote) != anchor.quoteHash) return null
    val boxes = normalizedBoxes(selection.boxes(anchor.rangeStart..anchor.rangeEnd))
    return boxes.takeIf { it.isNotEmpty() }
}

internal fun pagesNeedingMarkExtraction(
    pages: List<Int>,
    marks: List<PdfMark>,
    cache: PdfMarkPageCache
): List<Int> {
    if (cache.restricted || marks.isEmpty() || pages.isEmpty()) return emptyList()
    val highlightPages = HashSet<Int>()
    for (mark in marks) {
        if (mark.kind == PdfMarkKind.HIGHLIGHT && mark.page >= 1) highlightPages.add(mark.page)
    }
    if (highlightPages.isEmpty()) return emptyList()
    return pages.asSequence()
        .filter { it >= 1 }
        .distinct()
        .take(MAX_PDF_MARK_VISIBLE_PAGES)
        .filter { it in highlightPages && !cache.contains(it) }
        .toList()
}

/**
 * Loads one page's geometry into [cache]. Stops all further extraction when a PDF denies
 * text access ([SecurityException]), caches transient failures per page, and rethrows
 * [CancellationException] without poisoning the cache.
 */
internal suspend fun loadPdfMarkPage(
    cache: PdfMarkPageCache,
    page: Int,
    extract: suspend (Int) -> PdfSelection
): PdfMarkPageEntry? {
    if (page < 1 || cache.restricted) return null
    cache.get(page)?.let { return it }
    val selection = try {
        extract(page)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        cache.markRestricted()
        return null
    } catch (_: Exception) {
        cache.putUnavailable(page)
        return PdfMarkPageEntry.Unavailable
    } catch (_: OutOfMemoryError) {
        cache.putUnavailable(page)
        return PdfMarkPageEntry.Unavailable
    }
    cache.putSelection(page, selection)
    return PdfMarkPageEntry.Loaded(selection)
}

internal fun resolvePdfMarkPaints(
    pages: List<Int>,
    marks: List<PdfMark>,
    cache: PdfMarkPageCache
): Map<Int, List<PdfMarkPaint>> {
    if (cache.restricted || marks.isEmpty() || pages.isEmpty()) return emptyMap()
    val activePages = pages.asSequence()
        .filter { it >= 1 }
        .distinct()
        .take(MAX_PDF_MARK_VISIBLE_PAGES)
        .toList()
    if (activePages.isEmpty()) return emptyMap()

    val result = LinkedHashMap<Int, List<PdfMarkPaint>>()
    for (page in activePages) {
        val loaded = cache.get(page) as? PdfMarkPageEntry.Loaded ?: continue
        val paints = ArrayList<PdfMarkPaint>()
        for (mark in marks) {
            if (mark.page != page || mark.kind != PdfMarkKind.HIGHLIGHT) continue
            val boxes = revalidatePdfHighlight(mark, loaded.selection) ?: continue
            paints.add(PdfMarkPaint(boxes = boxes, color = mark.color.paintColor))
        }
        if (paints.isNotEmpty()) result[page] = paints
    }
    return result
}

internal fun evaluatePageResolutions(
    page: Int,
    marks: List<PdfMark>,
    cache: PdfMarkPageCache
): Map<String, PdfMarkResolution> {
    if (page < 1) return emptyMap()
    val out = HashMap<String, PdfMarkResolution>()
    val entry = if (cache.restricted) null else cache.get(page)
    for (mark in marks) {
        if (mark.kind != PdfMarkKind.HIGHLIGHT || mark.page != page) continue
        out[mark.id] = when {
            cache.restricted -> PdfMarkResolution.RESTRICTED
            entry is PdfMarkPageEntry.Loaded ->
                if (revalidatePdfHighlight(mark, entry.selection) != null) {
                    PdfMarkResolution.RESOLVED
                } else {
                    PdfMarkResolution.UNRESOLVED
                }
            entry is PdfMarkPageEntry.Unavailable -> PdfMarkResolution.UNAVAILABLE
            else -> PdfMarkResolution.UNCHECKED
        }
    }
    return out
}

internal fun newPdfBookmark(
    page: Int,
    note: String = "",
    now: Long = System.currentTimeMillis(),
    id: String = UUID.randomUUID().toString()
): PdfMark? {
    if (page < 1 || id.isBlank()) return null
    return PdfMark(
        id = id,
        page = page,
        kind = PdfMarkKind.BOOKMARK,
        color = PdfMarkColor.YELLOW,
        note = sanitizePdfMarkNote(note),
        anchor = null,
        createdAt = now,
        updatedAt = now
    )
}

internal fun newPdfHighlight(
    page: Int,
    anchor: PdfMarkAnchor,
    color: PdfMarkColor = PdfMarkColor.YELLOW,
    note: String = "",
    now: Long = System.currentTimeMillis(),
    id: String = UUID.randomUUID().toString()
): PdfMark? {
    if (page < 1 || id.isBlank()) return null
    if (anchor.rangeStart < 0 || anchor.rangeEnd < anchor.rangeStart) return null
    if (!isPdfMarkSha256(anchor.quoteHash) || !isPdfMarkSha256(anchor.pageHash)) return null
    return PdfMark(
        id = id,
        page = page,
        kind = PdfMarkKind.HIGHLIGHT,
        color = color,
        note = sanitizePdfMarkNote(note),
        anchor = anchor,
        createdAt = now,
        updatedAt = now
    )
}

internal fun sortPdfMarks(marks: List<PdfMark>): List<PdfMark> =
    marks.sortedWith(
        compareBy<PdfMark>(
            { it.page },
            { if (it.kind == PdfMarkKind.BOOKMARK) 0 else 1 },
            { it.anchor?.rangeStart ?: -1 },
            { it.createdAt },
            { it.id }
        )
    )

internal fun mergePdfMarks(existing: List<PdfMark>, incoming: List<PdfMark>): List<PdfMark> {
    if (incoming.isEmpty()) return sortPdfMarks(existing)
    val byId = LinkedHashMap<String, PdfMark>()
    for (mark in existing) {
        byId[mark.id] = mark
    }
    for (mark in incoming) {
        val prior = byId[mark.id]
        if (prior != null) {
            if (mark.updatedAt > prior.updatedAt) byId[mark.id] = mark
            continue
        }
        val duplicate = byId.values.any { sameMarkContent(it, mark) }
        if (!duplicate) {
            byId[mark.id] = mark
        }
    }
    return sortPdfMarks(byId.values.toList())
}

private fun sameMarkContent(a: PdfMark, b: PdfMark): Boolean =
    a.kind == b.kind &&
        a.page == b.page &&
        a.color == b.color &&
        a.note == b.note &&
        a.anchor == b.anchor

internal fun pdfMarksStorageKey(sourceId: String): String = "doc:$sourceId"

/**
 * Local SharedPreferences store for original-PDF marks keyed by viewport/book ID.
 * Uses kotlinx.serialization.json DOM builders (API 24 safe, no reflection or extra ProGuard rules).
 */
internal class PdfMarksStore(private val prefs: SharedPreferences) {

    fun load(sourceId: String?): List<PdfMark> {
        if (sourceId.isNullOrBlank()) return emptyList()
        val raw = synchronized(lock) { prefs.getString(pdfMarksStorageKey(sourceId), null) }
        return decodePdfMarks(raw)
    }

    fun save(sourceId: String?, marks: List<PdfMark>) {
        if (sourceId.isNullOrBlank()) return
        val key = pdfMarksStorageKey(sourceId)
        val sorted = sortPdfMarks(marks)
        synchronized(lock) {
            val editor = prefs.edit()
            if (sorted.isEmpty()) {
                editor.remove(key)
            } else {
                editor.putString(key, encodePdfMarks(sorted))
            }
            editor.apply()
        }
    }

    /**
     * Atomically merges marks from [fromId] into [toId] and clears [fromId] in one
     * SharedPreferences transaction. Preserves existing and unresolved marks safely.
     */
    fun migrate(fromId: String, toId: String): Boolean {
        if (fromId.isBlank() || toId.isBlank() || fromId == toId) return false
        val fromKey = pdfMarksStorageKey(fromId)
        val toKey = pdfMarksStorageKey(toId)
        synchronized(lock) {
            val fromMarks = decodePdfMarks(prefs.getString(fromKey, null))
            if (fromMarks.isEmpty()) return false
            val toMarks = decodePdfMarks(prefs.getString(toKey, null))
            val merged = mergePdfMarks(existing = toMarks, incoming = fromMarks)
            prefs.edit()
                .putString(toKey, encodePdfMarks(merged))
                .remove(fromKey)
                .apply()
            return true
        }
    }

    companion object {
        private val lock = Any()
    }
}

internal fun encodePdfMarks(marks: List<PdfMark>): String {
    val root = buildJsonObject {
        put("v", PDF_MARKS_FORMAT_VERSION)
        put("marks", buildJsonArray {
            for (mark in marks) {
                add(buildJsonObject {
                    put("id", mark.id)
                    put("page", mark.page)
                    put("kind", mark.kind.wire)
                    put("color", mark.color.wire)
                    put("note", mark.note)
                    put("createdAt", mark.createdAt)
                    put("updatedAt", mark.updatedAt)
                    mark.anchor?.let { anchor ->
                        put("rangeStart", anchor.rangeStart)
                        put("rangeEnd", anchor.rangeEnd)
                        put("quote", anchor.quote)
                        put("contextBefore", anchor.contextBefore)
                        put("contextAfter", anchor.contextAfter)
                        put("quoteHash", anchor.quoteHash)
                        put("pageHash", anchor.pageHash)
                    }
                })
            }
        })
    }
    return root.toString()
}

internal fun decodePdfMarks(raw: String?): List<PdfMark> {
    if (raw.isNullOrBlank()) return emptyList()
    val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
    if (root.intField("v") != PDF_MARKS_FORMAT_VERSION) return emptyList()
    val array = root["marks"] as? JsonArray ?: return emptyList()
    val out = ArrayList<PdfMark>(array.size)
    val seenIds = HashSet<String>(array.size)
    for (element in array) {
        val obj = element as? JsonObject ?: continue
        val mark = decodeMark(obj) ?: continue
        if (seenIds.add(mark.id)) {
            out.add(mark)
        }
    }
    return sortPdfMarks(out)
}

private fun decodeMark(obj: JsonObject): PdfMark? {
    val id = obj.stringField("id")?.takeIf { it.isNotBlank() } ?: return null
    val page = obj.intField("page")?.takeIf { it >= 1 } ?: return null
    val kind = PdfMarkKind.fromWire(obj.stringField("kind")) ?: return null
    val color = PdfMarkColor.fromWire(obj.stringField("color"))
    val note = sanitizePdfMarkNote(obj.stringField("note").orEmpty())
    val createdAt = obj.longField("createdAt") ?: 0L
    val updatedAt = obj.longField("updatedAt") ?: createdAt

    val anchor = if (kind == PdfMarkKind.HIGHLIGHT) {
        val rangeStart = obj.intField("rangeStart") ?: return null
        val rangeEnd = obj.intField("rangeEnd") ?: return null
        val quoteHash = obj.stringField("quoteHash") ?: return null
        val pageHash = obj.stringField("pageHash") ?: return null
        if (rangeStart < 0 || rangeEnd < rangeStart) return null
        if (!isPdfMarkSha256(quoteHash) || !isPdfMarkSha256(pageHash)) return null
        val quote = collapseWhitespace(obj.stringField("quote").orEmpty()).take(MAX_PDF_MARK_QUOTE_LENGTH)
        val before = collapseWhitespace(obj.stringField("contextBefore").orEmpty()).takeLast(MAX_PDF_MARK_CONTEXT_LENGTH)
        val after = collapseWhitespace(obj.stringField("contextAfter").orEmpty()).take(MAX_PDF_MARK_CONTEXT_LENGTH)
        PdfMarkAnchor(
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
            quote = quote,
            contextBefore = before,
            contextAfter = after,
            quoteHash = quoteHash,
            pageHash = pageHash
        )
    } else {
        null
    }

    return PdfMark(
        id = id,
        page = page,
        kind = kind,
        color = color,
        note = note,
        anchor = anchor,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}

private fun JsonObject.stringField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.intField(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun JsonObject.longField(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

private fun collapseWhitespace(text: String): String =
    text.replace(PDF_MARKS_WHITESPACE, " ").trim()

internal fun pdfMarkSha256(text: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        out[i * 2] = PDF_MARKS_HEX[v ushr 4]
        out[i * 2 + 1] = PDF_MARKS_HEX[v and 0x0F]
    }
    return String(out)
}

internal fun isPdfMarkSha256(value: String): Boolean {
    if (value.length != 64) return false
    for (i in 0 until 64) {
        val c = value[i]
        if (c !in '0'..'9' && c !in 'a'..'f') return false
    }
    return true
}
