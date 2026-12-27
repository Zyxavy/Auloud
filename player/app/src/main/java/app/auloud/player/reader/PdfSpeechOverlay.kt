package app.auloud.player.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import app.auloud.player.bundle.ChapterText
import app.auloud.player.playback.PdfSpeaking
import app.auloud.player.tts.StreamTextRange
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

/** Highlight boxes for the active audible sentence on one physical PDF page. */
internal data class PdfSpeechHighlight(
    val page: Int,
    val boxes: List<PdfGlyph>
)

/**
 * Builds a [PdfSpeaking] from an imported chapter's active sentence.
 *
 * Returns null unless playback is active and the active sentence carries a valid
 * 1-based source PDF page. The returned [PdfSpeaking.text] joins all sentences on
 * that page in chapter order so whole-page verification can distinguish repeated
 * sentences conservatively before drawing any highlight.
 */
internal fun chapterPdfSpeaking(
    chapter: ChapterText?,
    sid: Int?,
    playing: Boolean = true
): PdfSpeaking? {
    if (!playing || chapter == null || sid == null) return null
    var activePage: Int? = null
    for (block in chapter.blocks) {
        for (sentence in block.sentences) {
            if (sentence.sid == sid) {
                activePage = sentence.page
                break
            }
        }
        if (activePage != null) break
    }
    val page = activePage?.takeIf { it >= 1 } ?: return null
    val out = StringBuilder()
    var activeRange = IntRange.EMPTY
    for (block in chapter.blocks) {
        for (sentence in block.sentences) {
            if (sentence.page != page) continue
            if (out.isNotEmpty()) out.append(' ')
            val start = out.length
            out.append(sentence.text)
            val end = out.length - 1
            if (sentence.sid == sid && activeRange.isEmpty()) {
                var trimStart = start
                var trimEnd = end
                while (trimStart <= trimEnd && out[trimStart].isWhitespace()) trimStart++
                while (trimEnd >= trimStart && out[trimEnd].isWhitespace()) trimEnd--
                if (trimStart <= trimEnd) activeRange = trimStart..trimEnd
            }
        }
    }
    if (activeRange.isEmpty()) return null
    return PdfSpeaking(page = page, sid = sid, text = out.toString(), range = activeRange)
}

/** Match the entire page first. A running header or a chapter break may leave only
 * a unique excerpt in common. Never guess between repeated occurrences. */
internal fun pdfTextMatch(source: String, range: IntRange, target: String): IntRange? {
    if (range.isEmpty() || range.first !in source.indices || range.last !in source.indices) return null
    var first = range.first
    var last = range.last
    while (first <= last && source[first].isWhitespace()) first++
    while (last >= first && source[last].isWhitespace()) last--
    if (first > last) return null
    if (source == target) return first..last

    fun compact(text: String) = text.filterNot { it.isWhitespace() || it == '\u00ad' }
    val page = compact(source)
    val printed = compact(target)
    val prefix = compact(source.substring(0, first)).length
    val excerpt = compact(source.substring(first, last + 1))
    if (excerpt.isEmpty()) return null
    fun String.uniqueIndex(needle: String): Int? {
        val at = indexOf(needle)
        return at.takeIf { it >= 0 && indexOf(needle, it + 1) < 0 }
    }
    val at = printed.uniqueIndex(page)?.plus(prefix) ?: run {
        if (excerpt.length < 4 || page.uniqueIndex(excerpt) != prefix) return null
        printed.uniqueIndex(excerpt) ?: return null
    }
    var offset = 0
    var start = -1
    for (i in target.indices) {
        if (target[i].isWhitespace() || target[i] == '\u00ad') continue
        if (offset == at) start = i
        if (++offset == at + excerpt.length) return start..i
    }
    return null
}

internal fun resolvePdfSpeakingRange(speaking: PdfSpeaking, selection: PdfSelection): IntRange? =
    if (selection.uncertain) null else pdfTextMatch(speaking.text, speaking.range, selection.text)

/** Word offsets are UTF-16, end exclusive, relative to the audible sentence.
 * Align the sentence before narrowing so a repeated word cannot jump to another line. */
internal fun pdfWordRange(
    speaking: PdfSpeaking, selection: PdfSelection, sentence: IntRange, word: StreamTextRange?
): IntRange {
    if (word == null || word.sid != speaking.sid || word.start < 0 || word.end <= word.start ||
        word.end > speaking.range.last - speaking.range.first + 1) return sentence
    val text = speaking.text.substring(speaking.range)
    if (text[word.start].isLowSurrogate() || text[word.end - 1].isHighSurrogate()) return sentence
    val local = pdfTextMatch(text, word.start until word.end, selection.text.substring(sentence)) ?: return sentence
    return (sentence.first + local.first)..(sentence.first + local.last)
}

/**
 * Produces normalized highlight boxes only when [speaking] matches [selectionPage]
 * and aligns conservatively against [selection].
 */
internal fun pdfSpeechHighlight(
    speaking: PdfSpeaking?,
    selectionPage: Int,
    selection: PdfSelection?,
    word: StreamTextRange? = null
): PdfSpeechHighlight? {
    if (speaking == null || selection == null || speaking.page != selectionPage) return null
    val mapped = resolvePdfSpeakingRange(speaking, selection) ?: return null
    val boxes = selection.boxes(pdfWordRange(speaking, selection, mapped, word))
    return if (boxes.isEmpty()) null else PdfSpeechHighlight(speaking.page, boxes)
}

/** Bounded LRU cache of extracted page geometry (null entries record failed extractions). */
internal class PdfSelectionCache(private val maxEntries: Int = 2) {
    private data class Entry(val selection: PdfSelection?)
    private val entries = LinkedHashMap<Int, Entry>(maxEntries + 1, 0.75f, true)

    fun contains(page: Int): Boolean = entries.containsKey(page)

    fun get(page: Int): PdfSelection? = entries[page]?.selection

    fun put(page: Int, selection: PdfSelection?) {
        if (maxEntries <= 0) return
        entries[page] = Entry(selection)
        while (entries.size > maxEntries) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    fun clear() {
        entries.clear()
    }
}

/** UI-thread observable wrapper around [PdfSelectionCache]. */
internal class PdfSpeechCache(maxEntries: Int = 2) {
    private val backing = PdfSelectionCache(maxEntries)
    var revision by mutableIntStateOf(0)
        private set

    fun contains(page: Int): Boolean {
        revision
        return backing.contains(page)
    }

    fun get(page: Int): PdfSelection? {
        revision
        return backing.get(page)
    }

    fun put(page: Int, selection: PdfSelection?) {
        if (backing.contains(page) && backing.get(page) === selection) return
        backing.put(page, selection)
        revision++
    }

    suspend fun load(page: Int, extract: suspend (Int) -> PdfSelection?): PdfSelection? {
        if (backing.contains(page)) return backing.get(page)
        val result = loadPdfSelectionForSpeech(backing, page, extract)
        revision++
        return result
    }

    fun clear() {
        backing.clear()
        revision++
    }
}

/**
 * Loads page geometry once per page and caches failures so advancing sentences on the
 * same page never re-extract. Rethrows [CancellationException] without poisoning cache.
 */
internal suspend fun loadPdfSelectionForSpeech(
    cache: PdfSelectionCache,
    page: Int,
    extract: suspend (Int) -> PdfSelection?
): PdfSelection? {
    if (cache.contains(page)) return cache.get(page)
    val extracted = try {
        extract(page)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
    if (cache.contains(page) && cache.get(page) != null) return cache.get(page)
    cache.put(page, extracted)
    return extracted
}

/**
 * Page whose geometry should be extracted for speech highlighting, or null while
 * idle or browsing away from the spoken page.
 */
internal fun pdfSpeechExtractionPage(
    speaking: PdfSpeaking?,
    count: Int,
    following: Boolean,
    visiblePages: Collection<Int>
): Int? {
    val page = speaking?.page ?: return null
    if (count <= 0 || page !in 1..count) return null
    return if (following || page in visiblePages) page else null
}

/** Shows Back to now whenever follow is suspended and an audible or timed target exists. */
internal fun shouldShowPdfBackToNow(
    following: Boolean,
    targetAudioPage: Int?,
    hasSelection: Boolean
): Boolean = !following && targetAudioPage != null && !hasSelection

/**
 * Computes the next viewport to keep [targetPage] (and [boxes], when available) visible
 * while following audio, including zoom, horizontal pan, crop margins, and continuous or
 * paged scrolling. Returns null when follow is suppressed or the target is already in view.
 */
internal fun followPdfSpeechViewport(
    view: PdfViewport,
    targetPage: Int,
    boxes: List<PdfGlyph>,
    paneWidth: Int,
    paneHeight: Int,
    count: Int,
    pageHeight: (Int) -> Float
): PdfViewport? {
    if (!view.following || count <= 0 || targetPage !in 1..count) return null
    if (paneWidth <= 0 || paneHeight <= 0) {
        return if (view.page != targetPage) view.at(targetPage) else null
    }

    val shown = view.scroll(0f, count, paneHeight, pageHeight)
    val validBoxes = boxes.filter {
        it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() &&
            it.right > it.left && it.bottom > it.top
    }
    if (validBoxes.isEmpty()) {
        if (shown.page == targetPage) return null
        val fallback = view.at(targetPage).scroll(0f, count, paneHeight, pageHeight)
        return if (sameViewportPosition(fallback, shown)) null else fallback
    }

    val crop = view.crop / 100f
    val span = (1f - 2f * crop).coerceAtLeast(0.01f)
    val targetHeight = pageHeight(targetPage).coerceAtLeast(16f)
    val contentWidth = paneWidth * view.zoom
    val overflow = (contentWidth - paneWidth).coerceAtLeast(0f)

    val first = validBoxes.first()
    val allLeftPx = (((validBoxes.minOf { it.left } - crop) / span) * contentWidth).coerceIn(0f, contentWidth)
    val allRightPx = (((validBoxes.maxOf { it.right } - crop) / span) * contentWidth).coerceIn(allLeftPx, contentWidth)
    val firstLeftPx = (((first.left - crop) / span) * contentWidth).coerceIn(0f, contentWidth)
    val firstRightPx = (((first.right - crop) / span) * contentWidth).coerceIn(firstLeftPx, contentWidth)
    val useAllX = (allRightPx - allLeftPx) <= paneWidth * 0.92f
    val boxLeftPx = if (useAllX) allLeftPx else firstLeftPx
    val boxRightPx = if (useAllX) allRightPx else firstRightPx
    val boxWidthPx = boxRightPx - boxLeftPx

    val firstTopPx = (((first.top - crop) / span) * targetHeight).coerceIn(0f, targetHeight)
    val firstBottomPx = (((first.bottom - crop) / span) * targetHeight).coerceIn(firstTopPx, targetHeight)
    val allTopPx = (((validBoxes.minOf { it.top } - crop) / span) * targetHeight).coerceIn(0f, targetHeight)
    val allBottomPx = (((validBoxes.maxOf { it.bottom } - crop) / span) * targetHeight).coerceIn(allTopPx, targetHeight)
    val firstHeightPx = firstBottomPx - firstTopPx
    val allHeightPx = allBottomPx - allTopPx

    val nextX = if (overflow <= 0f) {
        shown.x
    } else {
        val windowLeft = overflow * shown.x
        val windowRight = windowLeft + paneWidth
        val visibleX = if (boxWidthPx <= paneWidth) {
            boxLeftPx >= windowLeft - 1f && boxRightPx <= windowRight + 1f
        } else {
            boxLeftPx >= windowLeft - 1f && boxLeftPx <= windowLeft + paneWidth * 0.35f
        }
        if (visibleX) {
            shown.x
        } else {
            val padX = if (boxWidthPx >= paneWidth) {
                paneWidth * 0.04f
            } else {
                minOf(paneWidth * 0.08f, (paneWidth - boxWidthPx) * 0.5f)
            }
            ((boxLeftPx - padX).coerceIn(0f, overflow)) / overflow
        }
    }

    val pageTop: Float? = when {
        targetPage == shown.page -> -shown.y * pageHeight(shown.page)
        shown.paged || targetPage < shown.page -> null
        else -> {
            var top = (1f - shown.y) * pageHeight(shown.page)
            var p = shown.page + 1
            while (p < targetPage && top < paneHeight) {
                top += pageHeight(p++)
            }
            if (p == targetPage && top < paneHeight) top else null
        }
    }

    val comfortBottom = paneHeight * 0.85f
    val visibleY = if (pageTop == null) {
        false
    } else {
        val firstTopScreen = pageTop + firstTopPx
        val firstBottomScreen = pageTop + firstBottomPx
        val allBottomScreen = pageTop + allBottomPx
        val wholeFits = allHeightPx <= paneHeight * 0.8f
        if (wholeFits) {
            firstTopScreen >= -1f && allBottomScreen <= paneHeight + 1f && firstTopScreen <= comfortBottom
        } else {
            firstTopScreen >= -1f && firstBottomScreen <= paneHeight + 1f && firstTopScreen <= comfortBottom
        }
    }

    val candidate = if (visibleY) {
        shown.copy(x = nextX)
    } else {
        val anchorOffset = if (firstHeightPx > paneHeight * 0.5f) paneHeight * 0.1f else paneHeight / 3f
        val desiredY = ((firstTopPx - anchorOffset).coerceAtLeast(0f) / targetHeight).coerceIn(0f, 1f)
        shown.copy(page = targetPage, x = nextX, y = desiredY).scroll(0f, count, paneHeight, pageHeight)
    }

    return if (sameViewportPosition(candidate, shown)) null else candidate
}

private fun sameViewportPosition(a: PdfViewport, b: PdfViewport): Boolean =
    a.page == b.page && abs(a.x - b.x) < 1e-4f && abs(a.y - b.y) < 1e-4f
