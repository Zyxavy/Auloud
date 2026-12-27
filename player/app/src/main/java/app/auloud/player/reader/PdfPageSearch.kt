package app.auloud.player.reader

import android.content.Context
import android.os.ParcelFileDescriptor
import app.auloud.player.ingest.MAX_PDF_BYTES
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageTree
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.Writer
import java.security.MessageDigest
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal const val MAX_PDF_SEARCH_QUERY_CHARS: Int = 200
internal const val MAX_PDF_SEARCH_RESULTS: Int = 100
internal const val MAX_PDF_SEARCH_HITS_PER_PAGE: Int = 25
internal const val MAX_PDF_SEARCH_FILTER_BYTES: Int = 2 * 1024 * 1024
internal const val MAX_PDF_SEARCH_CACHED_CHARS: Int = 256_000
internal const val MAX_PDF_SEARCH_SELECTIONS: Int = 2
internal const val MAX_PDF_SEARCH_SOURCES: Int = 2
internal const val MAX_PDF_SEARCH_SNIPPET_CHARS: Int = 140

private const val TRIGRAM_BITS: Int = 4096
private const val TRIGRAM_MASK: Int = TRIGRAM_BITS - 1
private const val TRIGRAM_WORDS: Int = TRIGRAM_BITS / 64
private const val FILTER_BYTES_PER_PAGE: Int = TRIGRAM_WORDS * 8

private const val STATE_UNINDEXED: Byte = 0
private const val STATE_EMPTY: Byte = 1
private const val STATE_TEXT: Byte = 2
private const val STATE_FAILED: Byte = 3

private val HEX_CHARS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
)

internal enum class PdfPageSearchStatus {
    IDLE,
    PREPARING,
    SEARCHING,
    PAUSED,
    COMPLETED,
    PERMISSION_DENIED,
    FAILED
}

internal data class PdfPageSearchHit(
    val page: Int,
    val matchRange: IntRange,
    val matchedText: String,
    val pageTextHash: String,
    val snippet: String,
    val snippetMatchRange: IntRange,
    val uncertainOrder: Boolean
)

internal data class PdfPageSearchState(
    val query: String = "",
    val status: PdfPageSearchStatus = PdfPageSearchStatus.IDLE,
    val totalPages: Int = 0,
    val scannedPages: Int = 0,
    val indexedPages: Int = 0,
    val currentPage: Int? = null,
    val hits: List<PdfPageSearchHit> = emptyList(),
    val hasSearchableText: Boolean = false,
    val failedPages: Int = 0,
    val limited: Boolean = false,
    val errorMessage: String? = null
) {
    val isActive: Boolean
        get() = status == PdfPageSearchStatus.PREPARING || status == PdfPageSearchStatus.SEARCHING

    val isPartial: Boolean
        get() = status == PdfPageSearchStatus.PAUSED ||
            (status == PdfPageSearchStatus.COMPLETED && (scannedPages < totalPages || failedPages > 0 || limited))

    val canResume: Boolean
        get() = status == PdfPageSearchStatus.PAUSED &&
            normalizePdfSearchQuery(query).isNotEmpty() &&
            (totalPages <= 0 || scannedPages < totalPages)

    val canRetry: Boolean
        get() = status == PdfPageSearchStatus.FAILED ||
            (status == PdfPageSearchStatus.COMPLETED && failedPages > 0)

    val progressFraction: Float
        get() = if (totalPages <= 0) 0f else (scannedPages.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
}

internal sealed interface PdfSearchVerification {
    data class Verified(
        val page: Int,
        val selection: PdfSelection,
        val matchRange: IntRange,
        val passage: PdfPassage?
    ) : PdfSearchVerification

    data class Stale(val reason: String) : PdfSearchVerification
    data class PermissionDenied(val reason: String) : PdfSearchVerification
    data class Failed(val reason: String) : PdfSearchVerification
}

/**
 * Reusable single-document session for incremental PDF search and result verification.
 *
 * Opening once per search session avoids copying the full PDF for every page while
 * still enforcing extraction permissions and cooperative cancellation.
 */
internal interface PdfPageSearchDocument : Closeable {
    val pageCount: Int
    val fingerprint: String
    fun extractPageGlyphs(page: Int, ensureActive: () -> Unit): List<PdfGlyph>
}

internal fun interface PdfPageSearchBackend {
    suspend fun open(source: OriginalPdfSource): PdfPageSearchDocument
}

internal data class CachedSearchPdf(val file: File, val sha256: String)

internal fun pdfSearchSourceKey(source: OriginalPdfSource): String =
    source.viewportId?.takeIf { it.isNotBlank() } ?: source.path

/** Scans from [startPage] to [count], then wraps to `1..(startPage - 1)`. */
internal fun searchPageOrder(count: Int, startPage: Int): IntArray {
    if (count <= 0) return IntArray(0)
    val start = startPage.coerceIn(1, count)
    return IntArray(count) { offset ->
        val raw = start + offset
        if (raw <= count) raw else raw - count
    }
}

private fun isSearchWhitespace(ch: Char): Boolean = ch.isWhitespace() || ch == '\u00A0'

internal fun normalizePdfSearchQuery(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val out = StringBuilder(trimmed.length)
    var inSpace = false
    for (ch in trimmed) {
        if (isSearchWhitespace(ch)) {
            if (!inSpace) {
                out.append(' ')
                inSpace = true
            }
        } else {
            out.append(ch)
            inSpace = false
        }
    }
    return out.toString()
}

private fun foldSearchQuery(normalizedQuery: String): String {
    if (normalizedQuery.isEmpty()) return ""
    val out = CharArray(normalizedQuery.length)
    for (i in normalizedQuery.indices) {
        val ch = normalizedQuery[i]
        out[i] = if (isSearchWhitespace(ch)) ' ' else ch.uppercaseChar().lowercaseChar()
    }
    return String(out)
}

private class FoldedPageText(
    val chars: CharArray,
    val origStart: IntArray,
    val origEnd: IntArray,
    val length: Int
)

private fun foldPageText(text: String): FoldedPageText {
    if (text.isEmpty()) return FoldedPageText(CharArray(0), IntArray(0), IntArray(0), 0)
    val chars = CharArray(text.length)
    val origStart = IntArray(text.length)
    val origEnd = IntArray(text.length)
    var len = 0
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (isSearchWhitespace(ch)) {
            val start = i
            while (i + 1 < text.length && isSearchWhitespace(text[i + 1])) i++
            if (len > 0) {
                chars[len] = ' '
                origStart[len] = start
                origEnd[len] = i
                len++
            }
        } else {
            chars[len] = ch.uppercaseChar().lowercaseChar()
            origStart[len] = i
            origEnd[len] = i
            len++
        }
        i++
    }
    if (len > 0 && chars[len - 1] == ' ') len--
    return FoldedPageText(chars, origStart, origEnd, len)
}

private fun trigramBit(a: Char, b: Char, c: Char): Int {
    var h = a.code
    h = 31 * h + b.code
    h = 31 * h + c.code
    h = h xor (h ushr 12)
    return h and TRIGRAM_MASK
}

private fun buildTrigramFilter(folded: FoldedPageText): LongArray {
    val words = LongArray(TRIGRAM_WORDS)
    for (i in 2 until folded.length) {
        val bit = trigramBit(folded.chars[i - 2], folded.chars[i - 1], folded.chars[i])
        words[bit ushr 6] = words[bit ushr 6] or (1L shl (bit and 63))
    }
    return words
}

private fun filterMayContain(words: LongArray, foldedQuery: String): Boolean {
    if (foldedQuery.isEmpty()) return false
    if (foldedQuery.length < 3 || foldedQuery.any { it.isSurrogate() }) return true
    for (i in 2 until foldedQuery.length) {
        val bit = trigramBit(foldedQuery[i - 2], foldedQuery[i - 1], foldedQuery[i])
        if ((words[bit ushr 6] and (1L shl (bit and 63))) == 0L) return false
    }
    return true
}

/**
 * Finds non-overlapping case-insensitive matches of [query] in [pageText],
 * collapsing whitespace runs so line/paragraph wraps match seamlessly while
 * returning exact inclusive ranges in [pageText].
 */
internal fun findPdfTextMatches(
    pageText: String,
    query: String,
    maxMatches: Int = MAX_PDF_SEARCH_HITS_PER_PAGE
): List<IntRange> {
    if (maxMatches <= 0 || pageText.isEmpty()) return emptyList()
    val normalized = normalizePdfSearchQuery(query)
    if (normalized.isEmpty()) return emptyList()
    val needle = foldSearchQuery(normalized)
    val folded = foldPageText(pageText)
    val needleLen = needle.length
    if (needleLen == 0 || needleLen > folded.length) return emptyList()

    val matches = ArrayList<IntRange>()
    val first = needle[0]
    val lastStart = folded.length - needleLen
    var pos = 0
    while (pos <= lastStart && matches.size < maxMatches) {
        if (folded.chars[pos] == first) {
            var matched = true
            for (k in 1 until needleLen) {
                if (folded.chars[pos + k] != needle[k]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                matches.add(folded.origStart[pos]..folded.origEnd[pos + needleLen - 1])
                pos += needleLen
                continue
            }
        }
        pos++
    }
    return matches
}

internal data class PdfSearchSnippet(val text: String, val matchRange: IntRange)

/**
 * Produces a bounded single-line snippet around [matchRange] with exact highlight
 * offsets inside the returned [PdfSearchSnippet.text].
 */
internal fun buildPdfSearchSnippet(
    pageText: String,
    matchRange: IntRange,
    maxChars: Int = MAX_PDF_SEARCH_SNIPPET_CHARS
): PdfSearchSnippet {
    require(pageText.isNotEmpty() && !matchRange.isEmpty())
    val safeStart = matchRange.first.coerceIn(0, pageText.lastIndex)
    val safeEnd = matchRange.last.coerceIn(safeStart, pageText.lastIndex)
    val limit = maxChars.coerceAtLeast(32)
    val matchLen = safeEnd - safeStart + 1
    val beforeBudget = ((limit - minOf(matchLen, limit / 2)) / 3).coerceAtLeast(16)

    var rawStart = (safeStart - beforeBudget).coerceAtLeast(0)
    if (rawStart > 0 && !isSearchWhitespace(pageText[rawStart]) && !isSearchWhitespace(pageText[rawStart - 1])) {
        var snapped = rawStart
        val maxSnap = minOf(safeStart, rawStart + 16)
        while (snapped < maxSnap && !isSearchWhitespace(pageText[snapped])) snapped++
        while (snapped < safeStart && isSearchWhitespace(pageText[snapped])) snapped++
        if (snapped < safeStart) rawStart = snapped
    }

    val out = StringBuilder(limit + 8)
    var inSpace = false
    var outMatchStart = -1
    var outMatchEnd = -1
    var i = rawStart
    var lastConsumed = rawStart - 1
    while (i < pageText.length) {
        val ch = pageText[i]
        val inMatch = i in safeStart..safeEnd
        if (isSearchWhitespace(ch)) {
            if (out.isNotEmpty() && !inSpace) {
                if (out.length >= limit && i > safeEnd) break
                out.append(' ')
                if (inMatch) {
                    if (outMatchStart < 0) outMatchStart = out.lastIndex
                    outMatchEnd = out.lastIndex
                }
                inSpace = true
            }
        } else {
            if (out.length >= limit && i > safeEnd) break
            if (out.length >= limit && outMatchStart >= 0 && outMatchEnd >= outMatchStart) break
            out.append(ch)
            if (inMatch) {
                if (outMatchStart < 0) outMatchStart = out.lastIndex
                outMatchEnd = out.lastIndex
            }
            inSpace = false
        }
        lastConsumed = i
        i++
    }

    if (out.isNotEmpty() && out[out.lastIndex] == ' ' && out.lastIndex > outMatchEnd) {
        out.setLength(out.length - 1)
    }

    val prefix = if (rawStart > 0) "..." else ""
    val suffix = if (lastConsumed < pageText.lastIndex) "..." else ""
    val finalText = prefix + out.toString() + suffix
    val shift = prefix.length
    val highlightStart = (if (outMatchStart >= 0) outMatchStart + shift else 0).coerceIn(0, finalText.lastIndex)
    val highlightEnd = (if (outMatchEnd >= 0) outMatchEnd + shift else highlightStart)
        .coerceIn(highlightStart, finalText.lastIndex)
    return PdfSearchSnippet(finalText, highlightStart..highlightEnd)
}

internal fun pdfSearchBytesToHex(bytes: ByteArray): String {
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[v ushr 4]
        out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
}

internal fun pdfSearchSha256(text: String): String =
    pdfSearchBytesToHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

/**
 * Process-local, bounded in-memory index for one PDF source.
 *
 * Stores no raw text on disk. Memory stays strictly bounded by capping both
 * trigram filter bytes ([maxFilterBytes]) and cached page text characters
 * ([maxCachedChars]), plus at most [maxSelections] full [PdfSelection] maps.
 */
internal class PdfPageSearchIndex(
    val sourceKey: String,
    val fingerprint: String,
    val pageCount: Int,
    private val maxFilterBytes: Int = MAX_PDF_SEARCH_FILTER_BYTES,
    private val maxCachedChars: Int = MAX_PDF_SEARCH_CACHED_CHARS,
    private val maxSelections: Int = MAX_PDF_SEARCH_SELECTIONS
) {
    internal data class CachedText(
        val text: String,
        val hash: String,
        val uncertain: Boolean
    )

    private val states = ByteArray(pageCount + 1)
    private val filters = LinkedHashMap<Int, LongArray>(64, 0.75f, true)
    private val texts = LinkedHashMap<Int, CachedText>(32, 0.75f, true)
    private val selections = PdfSelectionCache(maxSelections)
    private var filterBytes: Int = 0
    private var cachedChars: Int = 0
    private var indexedSuccessCount: Int = 0
    private var textPageCount: Int = 0
    private var failedCount: Int = 0

    @Synchronized
    fun isIndexed(page: Int): Boolean =
        page in 1..pageCount && states[page] != STATE_UNINDEXED

    @Synchronized
    fun isEmpty(page: Int): Boolean =
        page in 1..pageCount && states[page] == STATE_EMPTY

    @Synchronized
    fun isFailed(page: Int): Boolean =
        page in 1..pageCount && states[page] == STATE_FAILED

    @Synchronized
    fun indexedPagesCount(): Int = indexedSuccessCount

    @Synchronized
    fun failedPagesCount(): Int = failedCount

    @Synchronized
    fun hasAnyText(): Boolean = textPageCount > 0

    @Synchronized
    fun cachedTextChars(): Int = cachedChars

    @Synchronized
    fun retainedFilterBytes(): Int = filterBytes

    @Synchronized
    fun cachedText(page: Int): CachedText? = texts[page]

    @Synchronized
    fun cachedSelection(page: Int): PdfSelection? = selections.get(page)

    @Synchronized
    fun putSelection(page: Int, selection: PdfSelection) {
        if (page in 1..pageCount) selections.put(page, selection)
    }

    @Synchronized
    fun mayContain(page: Int, normalizedQuery: String): Boolean {
        if (page !in 1..pageCount) return false
        return when (states[page]) {
            STATE_EMPTY, STATE_FAILED -> false
            STATE_UNINDEXED -> true
            else -> {
                val filter = filters[page] ?: return true
                filterMayContain(filter, foldSearchQuery(normalizedQuery))
            }
        }
    }

    @Synchronized
    fun recordSelection(page: Int, selection: PdfSelection): CachedText? {
        if (page !in 1..pageCount) return null
        clearPageStats(page)
        val text = selection.text
        if (text.isBlank()) {
            states[page] = STATE_EMPTY
            indexedSuccessCount++
            removeFilterLocked(page)
            removeTextLocked(page)
            return null
        }

        states[page] = STATE_TEXT
        indexedSuccessCount++
        textPageCount++

        val folded = foldPageText(text)
        if (maxFilterBytes >= FILTER_BYTES_PER_PAGE) {
            putFilterLocked(page, buildTrigramFilter(folded))
        }
        val entry = CachedText(text, pdfSearchSha256(text), selection.uncertain)
        putTextLocked(page, entry)
        selections.put(page, selection)
        return entry
    }

    @Synchronized
    fun recordFailed(page: Int) {
        if (page !in 1..pageCount) return
        clearPageStats(page)
        states[page] = STATE_FAILED
        failedCount++
        removeFilterLocked(page)
        removeTextLocked(page)
    }

    /** Clears only failed pages so Retry reuses all previously indexed pages. */
    @Synchronized
    fun resetFailedPages(): Int {
        var cleared = 0
        for (page in 1..pageCount) {
            if (states[page] == STATE_FAILED) {
                states[page] = STATE_UNINDEXED
                failedCount--
                cleared++
            }
        }
        return cleared
    }

    @Synchronized
    fun trimMemory() {
        texts.clear()
        cachedChars = 0
        selections.clear()
    }

    private fun clearPageStats(page: Int) {
        when (states[page]) {
            STATE_EMPTY -> indexedSuccessCount--
            STATE_TEXT -> {
                indexedSuccessCount--
                textPageCount--
            }
            STATE_FAILED -> failedCount--
        }
    }

    private fun putFilterLocked(page: Int, words: LongArray) {
        removeFilterLocked(page)
        while (filters.isNotEmpty() && filterBytes + FILTER_BYTES_PER_PAGE > maxFilterBytes) {
            val oldest = filters.keys.firstOrNull() ?: break
            removeFilterLocked(oldest)
        }
        if (filterBytes + FILTER_BYTES_PER_PAGE <= maxFilterBytes) {
            filters[page] = words
            filterBytes += FILTER_BYTES_PER_PAGE
        }
    }

    private fun removeFilterLocked(page: Int) {
        if (filters.remove(page) != null) {
            filterBytes = (filterBytes - FILTER_BYTES_PER_PAGE).coerceAtLeast(0)
        }
    }

    private fun putTextLocked(page: Int, entry: CachedText) {
        removeTextLocked(page)
        val size = entry.text.length
        if (size > maxCachedChars) return
        while (texts.isNotEmpty() && cachedChars + size > maxCachedChars) {
            val oldest = texts.keys.firstOrNull() ?: break
            removeTextLocked(oldest)
        }
        if (cachedChars + size <= maxCachedChars) {
            texts[page] = entry
            cachedChars += size
        }
    }

    private fun removeTextLocked(page: Int) {
        val removed = texts.remove(page)
        if (removed != null) {
            cachedChars = (cachedChars - removed.text.length).coerceAtLeast(0)
        }
    }
}

/** Bounded process-local LRU store of resumable per-source PDF search indices. */
internal class PdfPageSearchStore(private val maxSources: Int = MAX_PDF_SEARCH_SOURCES) {
    private val bySource = LinkedHashMap<String, PdfPageSearchIndex>(maxSources + 1, 0.75f, true)

    @Synchronized
    fun getIfMatching(sourceKey: String, fingerprint: String, pageCount: Int): PdfPageSearchIndex? {
        val existing = bySource[sourceKey] ?: return null
        if (existing.fingerprint == fingerprint && existing.pageCount == pageCount) {
            return existing
        }
        bySource.remove(sourceKey)
        return null
    }

    @Synchronized
    fun peekIndexedPages(sourceKey: String, expectedCount: Int): Int {
        val existing = bySource[sourceKey] ?: return 0
        if (expectedCount > 0 && existing.pageCount != expectedCount) return 0
        return existing.indexedPagesCount()
    }

    @Synchronized
    fun put(index: PdfPageSearchIndex) {
        if (maxSources <= 0) return
        bySource[index.sourceKey] = index
        while (bySource.size > maxSources) {
            val oldest = bySource.keys.firstOrNull() ?: break
            bySource.remove(oldest)
        }
    }

    @Synchronized
    fun invalidate(sourceKey: String) {
        bySource.remove(sourceKey)
    }

    @Synchronized
    fun clear() {
        bySource.clear()
    }

    @Synchronized
    fun size(): Int = bySource.size

    companion object {
        val Shared = PdfPageSearchStore()
    }
}

/**
 * Coordinates incremental, cancellable, resumable PDF search and hit verification
 * over one reusable [PdfPageSearchDocument] session.
 */
internal class PdfPageSearchController(
    private val source: OriginalPdfSource,
    initialPageCount: Int,
    private val startPage: Int,
    private val backend: PdfPageSearchBackend,
    private val store: PdfPageSearchStore = PdfPageSearchStore.Shared,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxResults: Int = MAX_PDF_SEARCH_RESULTS,
    private val maxHitsPerPage: Int = MAX_PDF_SEARCH_HITS_PER_PAGE,
    private val maxFilterBytes: Int = MAX_PDF_SEARCH_FILTER_BYTES,
    private val maxCachedChars: Int = MAX_PDF_SEARCH_CACHED_CHARS
) : Closeable {

    private val sourceKey = pdfSearchSourceKey(source)
    private val sessionMutex = Mutex()
    private val closeLock = Any()
    private var inUse = 0
    private var closed = false

    private var openDoc: PdfPageSearchDocument? = null
    private var activeIndex: PdfPageSearchIndex? = null
    private var activeOrder: IntArray = IntArray(0)
    private var nextOrderPos: Int = 0
    private var activeNormalizedQuery: String = ""
    private val activeHits = ArrayList<PdfPageSearchHit>()
    private var activeRunFailedPages: Int = 0

    private val _state = MutableStateFlow(
        PdfPageSearchState(
            totalPages = initialPageCount.coerceAtLeast(0),
            indexedPages = store.peekIndexedPages(sourceKey, initialPageCount.coerceAtLeast(0))
        )
    )
    val state: StateFlow<PdfPageSearchState> = _state.asStateFlow()

    suspend fun search(query: String) {
        val normalized = normalizePdfSearchQuery(query.take(MAX_PDF_SEARCH_QUERY_CHARS))
        if (normalized.isEmpty()) {
            sessionMutex.withLock {
                activeNormalizedQuery = ""
                activeHits.clear()
                activeRunFailedPages = 0
                nextOrderPos = 0
                val total = openDoc?.pageCount ?: _state.value.totalPages
                val indexed = activeIndex?.indexedPagesCount() ?: store.peekIndexedPages(sourceKey, total)
                _state.value = PdfPageSearchState(
                    query = "",
                    status = PdfPageSearchStatus.IDLE,
                    totalPages = total,
                    indexedPages = indexed
                )
            }
            return
        }
        runIncrementalScan(rawQuery = query.take(MAX_PDF_SEARCH_QUERY_CHARS), normalized = normalized, resume = false, retryFailed = false)
    }

    suspend fun resume() {
        val current = _state.value
        if (!current.canResume) return
        val normalized = normalizePdfSearchQuery(current.query)
        if (normalized.isEmpty()) return
        runIncrementalScan(rawQuery = current.query, normalized = normalized, resume = true, retryFailed = false)
    }

    suspend fun retry() {
        val current = _state.value
        val normalized = normalizePdfSearchQuery(current.query)
        if (normalized.isEmpty()) return
        runIncrementalScan(rawQuery = current.query, normalized = normalized, resume = false, retryFailed = true)
    }

    suspend fun verifyHit(hit: PdfPageSearchHit): PdfSearchVerification = withContext(ioDispatcher) {
        sessionMutex.withLock {
            withActiveUse {
                val session = try {
                    ensureSessionLocked()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: SecurityException) {
                    store.invalidate(sourceKey)
                    return@withActiveUse PdfSearchVerification.PermissionDenied(securityMessage(error))
                } catch (_: OutOfMemoryError) {
                    store.clear()
                    return@withActiveUse PdfSearchVerification.Failed("Not enough memory to verify this result.")
                } catch (error: Exception) {
                    return@withActiveUse PdfSearchVerification.Failed(openErrorMessage(error))
                }

                val (doc, index) = session
                if (hit.page !in 1..doc.pageCount) {
                    store.invalidate(sourceKey)
                    return@withActiveUse PdfSearchVerification.Stale(
                        "This page is no longer available. Search again."
                    )
                }

                val ctx = currentCoroutineContext()
                val cached = index.cachedSelection(hit.page)
                val selection = if (cached != null && pdfSearchSha256(cached.text) == hit.pageTextHash) {
                    cached
                } else {
                    try {
                        val glyphs = doc.extractPageGlyphs(hit.page) { ctx.ensureActive() }
                        PdfSelection(glyphs).also { index.putSelection(hit.page, it) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: SecurityException) {
                        store.invalidate(sourceKey)
                        return@withActiveUse PdfSearchVerification.PermissionDenied(securityMessage(error))
                    } catch (_: OutOfMemoryError) {
                        index.trimMemory()
                        return@withActiveUse PdfSearchVerification.Failed("Not enough memory to verify this result.")
                    } catch (_: Exception) {
                        return@withActiveUse PdfSearchVerification.Failed("Could not verify page ${hit.page}.")
                    }
                }

                val actualHash = pdfSearchSha256(selection.text)
                if (actualHash != hit.pageTextHash) {
                    store.invalidate(sourceKey)
                    return@withActiveUse PdfSearchVerification.Stale(
                        "This result is no longer valid because the PDF changed. Search again."
                    )
                }
                val range = hit.matchRange
                if (range.isEmpty() ||
                    range.first !in selection.text.indices ||
                    range.last !in range.first..selection.text.lastIndex ||
                    selection.text.substring(range) != hit.matchedText
                ) {
                    return@withActiveUse PdfSearchVerification.Stale(
                        "This match is no longer valid. Search again."
                    )
                }
                val passage = if (!selection.uncertain &&
                    !selection.text[range.first].isWhitespace() &&
                    !selection.sentence(range.first).isEmpty()
                ) {
                    PdfPassage(selection, range.first)
                } else {
                    null
                }
                PdfSearchVerification.Verified(hit.page, selection, range, passage)
            }
        }
    }

    override fun close() {
        val toClose = synchronized(closeLock) {
            closed = true
            if (inUse == 0) {
                val doc = openDoc
                openDoc = null
                doc
            } else {
                null
            }
        }
        toClose?.closeQuietly()
    }

    private suspend fun runIncrementalScan(
        rawQuery: String,
        normalized: String,
        resume: Boolean,
        retryFailed: Boolean
    ): Unit = withContext(ioDispatcher) {
        sessionMutex.withLock {
            withActiveUse {
                val ctx = currentCoroutineContext()
                if (!resume || activeNormalizedQuery != normalized) {
                    activeNormalizedQuery = normalized
                    activeHits.clear()
                    activeRunFailedPages = 0
                    nextOrderPos = 0
                }
                if (retryFailed) {
                    activeIndex?.resetFailedPages()
                    if (openDoc == null) {
                        // Retry after a document open failure starts cleanly.
                        activeOrder = IntArray(0)
                    }
                }

                val previousTotal = openDoc?.pageCount ?: _state.value.totalPages
                val previousIndexed = activeIndex?.indexedPagesCount()
                    ?: store.peekIndexedPages(sourceKey, previousTotal)
                _state.value = PdfPageSearchState(
                    query = rawQuery,
                    status = if (openDoc == null) PdfPageSearchStatus.PREPARING else PdfPageSearchStatus.SEARCHING,
                    totalPages = previousTotal,
                    scannedPages = nextOrderPos,
                    indexedPages = previousIndexed,
                    hits = activeHits.toList(),
                    hasSearchableText = activeIndex?.hasAnyText() == true,
                    failedPages = activeRunFailedPages
                )

                val session = try {
                    ensureSessionLocked()
                } catch (cancelled: CancellationException) {
                    publishPaused(rawQuery)
                    throw cancelled
                } catch (error: SecurityException) {
                    store.invalidate(sourceKey)
                    closeOpenDocLocked()
                    _state.value = PdfPageSearchState(
                        query = rawQuery,
                        status = PdfPageSearchStatus.PERMISSION_DENIED,
                        totalPages = previousTotal,
                        errorMessage = securityMessage(error)
                    )
                    return@withActiveUse
                } catch (_: OutOfMemoryError) {
                    store.clear()
                    closeOpenDocLocked()
                    _state.value = PdfPageSearchState(
                        query = rawQuery,
                        status = PdfPageSearchStatus.FAILED,
                        totalPages = previousTotal,
                        errorMessage = "Not enough memory to search this PDF."
                    )
                    return@withActiveUse
                } catch (error: Exception) {
                    closeOpenDocLocked()
                    _state.value = PdfPageSearchState(
                        query = rawQuery,
                        status = PdfPageSearchStatus.FAILED,
                        totalPages = previousTotal,
                        errorMessage = openErrorMessage(error)
                    )
                    return@withActiveUse
                }

                val (doc, index) = session
                if (retryFailed) {
                    index.resetFailedPages()
                }
                val total = doc.pageCount
                if (total <= 0) {
                    _state.value = PdfPageSearchState(
                        query = rawQuery,
                        status = PdfPageSearchStatus.COMPLETED,
                        totalPages = 0,
                        scannedPages = 0,
                        indexedPages = 0,
                        hits = emptyList(),
                        hasSearchableText = false
                    )
                    return@withActiveUse
                }

                if (activeOrder.size != total) {
                    activeOrder = searchPageOrder(total, startPage)
                    if (!resume) nextOrderPos = 0
                    else nextOrderPos = nextOrderPos.coerceIn(0, total)
                }

                var limited = false
                var fastStepCount = 0
                try {
                    while (nextOrderPos < activeOrder.size) {
                        ctx.ensureActive()
                        val page = activeOrder[nextOrderPos]
                        val alreadyIndexed = index.isIndexed(page)
                        if (!alreadyIndexed || fastStepCount % 32 == 0) {
                            _state.value = PdfPageSearchState(
                                query = rawQuery,
                                status = PdfPageSearchStatus.SEARCHING,
                                totalPages = total,
                                scannedPages = nextOrderPos,
                                indexedPages = index.indexedPagesCount(),
                                currentPage = page,
                                hits = activeHits.toList(),
                                hasSearchableText = index.hasAnyText(),
                                failedPages = activeRunFailedPages
                            )
                        }
                        if (alreadyIndexed) {
                            fastStepCount++
                            if (fastStepCount % 32 == 0) yield()
                        }

                        val pageEntry = when {
                            index.isEmpty(page) -> null
                            index.isFailed(page) -> {
                                activeRunFailedPages++
                                null
                            }
                            alreadyIndexed -> {
                                if (!index.mayContain(page, normalized)) {
                                    null
                                } else {
                                    index.cachedText(page) ?: extractAndRecord(doc, index, page) {
                                        ctx.ensureActive()
                                    }
                                }
                            }
                            else -> extractAndRecord(doc, index, page) { ctx.ensureActive() }
                        }

                        if (pageEntry != null) {
                            val remaining = maxResults - activeHits.size
                            val pageCap = if (remaining > 0) minOf(maxHitsPerPage, remaining) else 0
                            val found = findPdfTextMatches(
                                pageText = pageEntry.text,
                                query = normalized,
                                maxMatches = pageCap + 1
                            )
                            var addedOnPage = 0
                            for (range in found) {
                                if (activeHits.size >= maxResults) {
                                    limited = true
                                    break
                                }
                                if (addedOnPage >= maxHitsPerPage) break
                                val snippet = buildPdfSearchSnippet(pageEntry.text, range)
                                activeHits.add(
                                    PdfPageSearchHit(
                                        page = page,
                                        matchRange = range,
                                        matchedText = pageEntry.text.substring(range),
                                        pageTextHash = pageEntry.hash,
                                        snippet = snippet.text,
                                        snippetMatchRange = snippet.matchRange,
                                        uncertainOrder = pageEntry.uncertain
                                    )
                                )
                                addedOnPage++
                            }
                            if (limited) {
                                nextOrderPos++
                                break
                            }
                            if (addedOnPage > 0 && alreadyIndexed) {
                                _state.value = PdfPageSearchState(
                                    query = rawQuery,
                                    status = PdfPageSearchStatus.SEARCHING,
                                    totalPages = total,
                                    scannedPages = nextOrderPos + 1,
                                    indexedPages = index.indexedPagesCount(),
                                    currentPage = page,
                                    hits = activeHits.toList(),
                                    hasSearchableText = index.hasAnyText(),
                                    failedPages = activeRunFailedPages
                                )
                            }
                        }

                        nextOrderPos++
                        if (!alreadyIndexed) {
                            _state.value = PdfPageSearchState(
                                query = rawQuery,
                                status = PdfPageSearchStatus.SEARCHING,
                                totalPages = total,
                                scannedPages = nextOrderPos,
                                indexedPages = index.indexedPagesCount(),
                                currentPage = page,
                                hits = activeHits.toList(),
                                hasSearchableText = index.hasAnyText(),
                                failedPages = activeRunFailedPages
                            )
                        }
                    }

                    _state.value = PdfPageSearchState(
                        query = rawQuery,
                        status = PdfPageSearchStatus.COMPLETED,
                        totalPages = total,
                        scannedPages = nextOrderPos,
                        indexedPages = index.indexedPagesCount(),
                        currentPage = null,
                        hits = activeHits.toList(),
                        hasSearchableText = index.hasAnyText(),
                        failedPages = activeRunFailedPages,
                        limited = limited
                    )
                } catch (cancelled: CancellationException) {
                    publishPaused(rawQuery)
                    throw cancelled
                } catch (error: SecurityException) {
                    store.invalidate(sourceKey)
                    closeOpenDocLocked()
                    _state.value = PdfPageSearchState(
                        query = rawQuery,
                        status = PdfPageSearchStatus.PERMISSION_DENIED,
                        totalPages = total,
                        errorMessage = securityMessage(error)
                    )
                }
            }
        }
    }

    private fun extractAndRecord(
        doc: PdfPageSearchDocument,
        index: PdfPageSearchIndex,
        page: Int,
        ensureActive: () -> Unit
    ): PdfPageSearchIndex.CachedText? = try {
        val glyphs = doc.extractPageGlyphs(page, ensureActive)
        val selection = PdfSelection(glyphs)
        index.recordSelection(page, selection)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (security: SecurityException) {
        throw security
    } catch (_: OutOfMemoryError) {
        index.trimMemory()
        index.recordFailed(page)
        activeRunFailedPages++
        null
    } catch (_: Exception) {
        index.recordFailed(page)
        activeRunFailedPages++
        null
    }

    private fun publishPaused(rawQuery: String) {
        val isClosed = synchronized(closeLock) { closed }
        if (isClosed) return
        val total = openDoc?.pageCount ?: _state.value.totalPages
        if (total > 0 && nextOrderPos >= total) return
        val index = activeIndex
        _state.value = PdfPageSearchState(
            query = rawQuery,
            status = PdfPageSearchStatus.PAUSED,
            totalPages = total,
            scannedPages = nextOrderPos,
            indexedPages = index?.indexedPagesCount() ?: store.peekIndexedPages(sourceKey, total),
            currentPage = null,
            hits = activeHits.toList(),
            hasSearchableText = index?.hasAnyText() == true,
            failedPages = activeRunFailedPages
        )
    }

    private suspend fun ensureSessionLocked(): Pair<PdfPageSearchDocument, PdfPageSearchIndex> {
        val existingDoc = openDoc
        val existingIndex = activeIndex
        if (existingDoc != null && existingIndex != null) {
            return existingDoc to existingIndex
        }
        val opened = backend.open(source)
        val retained = store.getIfMatching(sourceKey, opened.fingerprint, opened.pageCount)
        val index = retained ?: PdfPageSearchIndex(
            sourceKey = sourceKey,
            fingerprint = opened.fingerprint,
            pageCount = opened.pageCount,
            maxFilterBytes = maxFilterBytes,
            maxCachedChars = maxCachedChars
        ).also { store.put(it) }
        val replaced = synchronized(closeLock) {
            if (closed) {
                true
            } else {
                openDoc = opened
                activeIndex = index
                false
            }
        }
        if (replaced) {
            opened.closeQuietly()
            throw CancellationException("Search closed")
        }
        return opened to index
    }

    private fun closeOpenDocLocked() {
        val doc = synchronized(closeLock) {
            val existing = openDoc
            openDoc = null
            activeIndex = null
            existing
        }
        doc?.closeQuietly()
    }

    private inline fun <T> withActiveUse(block: () -> T): T {
        synchronized(closeLock) {
            if (closed) throw CancellationException("Search closed")
            inUse++
        }
        return try {
            block()
        } finally {
            val toClose = synchronized(closeLock) {
                inUse--
                if (closed && inUse == 0) {
                    val doc = openDoc
                    openDoc = null
                    doc
                } else {
                    null
                }
            }
            toClose?.closeQuietly()
        }
    }

    private fun securityMessage(error: SecurityException): String =
        error.message?.takeIf { it.isNotBlank() }
            ?: "Text search is unavailable because this PDF restricts text extraction or access was lost."

    private fun openErrorMessage(error: Exception): String =
        if (error.message?.contains("temporary copy limit", ignoreCase = true) == true) {
            "This PDF is too large to search offline."
        } else {
            "Cannot search this PDF. It may be damaged or unavailable."
        }
}

private fun Closeable.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}

/**
 * Copies [descriptor] once to a private cache file bounded by [maxBytes] while
 * computing its SHA-256 fingerprint. Deletes the temp file on any error or cancellation.
 */
internal suspend fun copySearchPdfWithDigest(
    cacheDir: File,
    descriptor: ParcelFileDescriptor,
    maxBytes: Long = MAX_PDF_BYTES
): CachedSearchPdf = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
    val temp = File.createTempFile("pdf-search-", ".pdf", cacheDir)
    var complete = false
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        temp.outputStream().use { output ->
            val buffer = ByteArray(8192)
            var copied = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                copied += read
                if (copied > maxBytes) throw IOException("Document exceeds the temporary copy limit")
                digest.update(buffer, 0, read)
                output.write(buffer, 0, read)
            }
        }
        complete = true
        CachedSearchPdf(temp, pdfSearchBytesToHex(digest.digest()))
    } finally {
        if (!complete) temp.delete()
    }
}

internal suspend fun openSearchDocumentWith(
    source: OriginalPdfSource,
    copyWithDigest: suspend (ParcelFileDescriptor) -> CachedSearchPdf,
    initResources: () -> Unit,
    openFile: (File, String) -> PdfPageSearchDocument
): PdfPageSearchDocument {
    currentCoroutineContext().ensureActive()
    val descriptor = source.storage.openReadDescriptor(source.path)
        ?: throw IOException("PDF source unavailable: ${source.path}")
    val cached = copyWithDigest(descriptor)
    var handedOff = false
    try {
        currentCoroutineContext().ensureActive()
        initResources()
        val document = openFile(cached.file, cached.sha256)
        handedOff = true
        return document
    } finally {
        if (!handedOff) cached.file.delete()
    }
}

/** Production Android PDFBox backend that opens one [PDDocument] per search session. */
internal class AndroidPdfPageSearchBackend(context: Context) : PdfPageSearchBackend {
    private val appContext = context.applicationContext ?: context

    override suspend fun open(source: OriginalPdfSource): PdfPageSearchDocument = openSearchDocumentWith(
        source = source,
        copyWithDigest = { descriptor -> copySearchPdfWithDigest(appContext.cacheDir, descriptor, MAX_PDF_BYTES) },
        initResources = { PDFBoxResourceLoader.init(appContext) },
        openFile = { file, sha256 -> PdfBoxSearchDocument.open(file, sha256) }
    )
}

private class PdfBoxSearchDocument private constructor(
    private val document: PDDocument,
    private val tempFile: File,
    override val fingerprint: String
) : PdfPageSearchDocument {
    override val pageCount: Int = document.numberOfPages
    private var closed = false

    override fun extractPageGlyphs(page: Int, ensureActive: () -> Unit): List<PdfGlyph> {
        ensureActive()
        requireExtractionPermitted(document.currentAccessPermission)
        require(page in 1..pageCount) { "PDF page $page out of 1..$pageCount" }
        val target = document.getPage(page - 1)
        if (!target.hasContents()) return emptyList()
        val cropBox = target.cropBox ?: target.mediaBox ?: return emptyList()
        val cropWidth = cropBox.width
        val cropHeight = cropBox.height
        if (!cropWidth.isFinite() || !cropHeight.isFinite() || cropWidth <= 0f || cropHeight <= 0f) {
            return emptyList()
        }
        val rotation = normalizePdfRotation(target.rotation)
        val stripper = SearchPageGlyphStripper(
            targetPage = target,
            cropWidth = cropWidth,
            cropHeight = cropHeight,
            pageRotation = rotation,
            maxGlyphs = MAX_PAGE_GLYPHS,
            ensureActive = ensureActive
        )
        stripper.writeText(document, SearchNullWriter)
        return stripper.glyphs
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            document.close()
        } catch (_: Exception) {
        } finally {
            tempFile.delete()
        }
    }

    companion object {
        fun open(file: File, sha256: String): PdfBoxSearchDocument {
            val document = try {
                PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
            } catch (error: InvalidPasswordException) {
                throw SecurityException("This PDF requires a password to extract text.", error)
            }
            try {
                requireExtractionPermitted(document.currentAccessPermission)
                return PdfBoxSearchDocument(document, file, sha256)
            } catch (error: Throwable) {
                try {
                    document.close()
                } catch (_: Exception) {
                }
                throw error
            }
        }
    }
}

private fun toSearchExtractedPosition(
    position: TextPosition,
    cropWidth: Float,
    cropHeight: Float,
    pageRotation: Int
): PdfExtractedPosition? {
    val text = normalizeGlyphText(position.unicode.orEmpty())
    if (text.isEmpty()) return null
    val matrix = position.textMatrix
    val bounds = normalizeGlyphBounds(
        startX = matrix.translateX,
        startY = matrix.translateY,
        endX = position.endX,
        endY = position.endY,
        ascentDx = matrix.shearX,
        ascentDy = matrix.scaleY,
        height = position.heightDir,
        cropWidth = cropWidth,
        cropHeight = cropHeight,
        pageRotation = pageRotation
    ) ?: return null
    val dirX = position.xDirAdj
    val dirY = position.yDirAdj
    val dirWidth = position.widthDirAdj
    val dirHeight = position.heightDir
    if (!dirX.isFinite() || !dirY.isFinite() || !dirWidth.isFinite() || !dirHeight.isFinite()) {
        return null
    }
    return PdfExtractedPosition(
        text = text,
        left = bounds.left,
        top = bounds.top,
        right = bounds.right,
        bottom = bounds.bottom,
        dir = position.dir,
        dirX = dirX,
        dirY = dirY,
        dirWidth = abs(dirWidth),
        dirHeight = abs(dirHeight),
        spaceWidth = abs(position.widthOfSpace)
    )
}

private class SearchPageGlyphStripper(
    private val targetPage: PDPage,
    private val cropWidth: Float,
    private val cropHeight: Float,
    private val pageRotation: Int,
    private val maxGlyphs: Int,
    private val ensureActive: () -> Unit
) : PDFTextStripper() {
    var glyphs: List<PdfGlyph> = emptyList()
        private set
    private var seenPositions = 0

    init {
        startPage = 0
        endPage = 0
    }

    override fun processPages(pages: PDPageTree) {
        ensureActive()
        if (!targetPage.hasContents()) return
        processPage(targetPage)
    }

    override fun processTextPosition(text: TextPosition) {
        ensureActive()
        if (text.unicode.isNullOrEmpty()) return
        if (seenPositions >= maxGlyphs) throw IOException("Page exceeds the selection limit")
        seenPositions++
        super.processTextPosition(text)
    }

    override fun writePage() {
        ensureActive()
        val articles = getCharactersByArticle().orEmpty().map { article ->
            article.mapNotNull { position ->
                ensureActive()
                toSearchExtractedPosition(position, cropWidth, cropHeight, pageRotation)
            }
        }
        glyphs = orderPageGlyphs(articles, pageRotation, maxGlyphs, ensureActive)
    }
}

private object SearchNullWriter : Writer() {
    override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
    override fun flush() = Unit
    override fun close() = Unit
}
