package app.auloud.player.reader

import app.auloud.player.ingest.SentenceSplitter
import app.auloud.player.ingest.StructureCleaner
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** Normalized 0..1 page-space glyph or line rectangle. */
internal data class PdfGlyph(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/**
 * Pure Kotlin page text model mapping normalized page glyphs (in reading order,
 * including whitespace and newline glyphs) to cleaned reversible speech text,
 * word/sentence spans, hit testing, line rectangles, and reading-order certainty.
 *
 * API 24 safe: pure Kotlin + `java.text.BreakIterator` + `java.text.Normalizer`.
 */
internal class PdfSelection(glyphs: List<PdfGlyph>) {

    private class IntList(initialCapacity: Int = 16) {
        var data = IntArray(initialCapacity)
            private set
        var size = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun pop() {
            if (size > 0) size--
        }

        operator fun get(index: Int): Int = data[index]
    }

    private class LineInfo(
        val id: Int,
        var left: Float,
        var top: Float,
        var right: Float,
        var bottom: Float,
        var crossStart: Float,
        var crossEnd: Float,
        var alongStart: Float,
        var alongEnd: Float
    ) {
        val glyphs = IntList(16)
        val crossCenter: Float get() = (crossStart + crossEnd) * 0.5f
        val crossSize: Float get() = crossEnd - crossStart
    }

    private data class SentenceSlot(val rawStart: Int, val rawEnd: Int, val trimmed: IntRange)

    private val sourceGlyphs: List<PdfGlyph> = glyphs
    private val hasBox = BooleanArray(glyphs.size) { i -> isValidBox(glyphs[i]) }
    private val glyphLineId = IntArray(glyphs.size) { -1 }
    private val glyphStart = IntArray(glyphs.size) { -1 }
    private val glyphEnd = IntArray(glyphs.size) { -1 }
    private val charGlyph = IntList(glyphs.size.coerceAtLeast(16))
    private val bridgedHyphens = HashMap<Int, Int>()
    private val extraGlyphs = HashMap<Int, MutableList<Int>>()
    private val lines = ArrayList<LineInfo>()
    private val isVertical: Boolean
    private val reverseReadingAlong: Boolean
    private val sentences: List<SentenceSlot>

    val text: String
    val uncertain: Boolean
    internal val sentenceRanges: List<IntRange> get() = sentences.map { it.trimmed }

    init {
        val orientation = detectOrientation(glyphs, hasBox)
        isVertical = orientation.vertical
        reverseReadingAlong = orientation.reverseAlong

        val intraLineUncertain = groupLines(glyphs)
        val lineOrderUncertain = detectLineOrderAmbiguity()
        uncertain = orientation.mixed || intraLineUncertain || lineOrderUncertain

        text = buildCleanedText(glyphs)
        sentences = buildSentences(text)
    }

    /** First cleaned character in reading order with its glyph center inside the viewport. */
    fun firstVisibleOffset(left: Float, top: Float, right: Float, bottom: Float): Int? {
        if (left >= right || top >= bottom) return null
        var first: Int? = null
        var baseline = Float.POSITIVE_INFINITY
        for (offset in text.indices) {
            if (text[offset].isWhitespace()) continue
            val index = charGlyph[offset]
            if (index < 0 || !hasBox[index]) continue
            val glyph = sourceGlyphs[index]
            if ((glyph.left + glyph.right) / 2 in left..right &&
                (glyph.top + glyph.bottom) / 2 in top..bottom) {
                if (isVertical || !uncertain) return offset
                // Some files store footnotes before the heading. Use the top
                // visible line, preserving source order within its baseline.
                if (glyph.bottom < baseline - (glyph.bottom - glyph.top) * .5f) {
                    first = offset
                    baseline = glyph.bottom
                }
            }
        }
        return first
    }

    /** Maps a normalized 0..1 page point to a cleaned offset in [text], or null if none. */
    fun hit(x: Float, y: Float): Int? {
        if (text.isEmpty() || !x.isFinite() || !y.isFinite() || lines.isEmpty()) return null

        var directGlyph = -1
        var directDistSq = Float.POSITIVE_INFINITY
        var directArea = Float.POSITIVE_INFINITY
        for (line in lines) {
            if (x < line.left || x > line.right || y < line.top || y > line.bottom) continue
            for (k in 0 until line.glyphs.size) {
                val gIdx = line.glyphs[k]
                val g = sourceGlyphs[gIdx]
                if (x in g.left..g.right && y in g.top..g.bottom) {
                    val cx = (g.left + g.right) * 0.5f
                    val cy = (g.top + g.bottom) * 0.5f
                    val dSq = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                    val area = (g.right - g.left) * (g.bottom - g.top)
                    if (dSq < directDistSq || (dSq == directDistSq && area < directArea)) {
                        directDistSq = dSq
                        directArea = area
                        directGlyph = gIdx
                    }
                }
            }
        }
        if (directGlyph >= 0) return offsetInGlyph(directGlyph, x, y)

        var bestGlyph = -1
        var bestDistSq = Float.POSITIVE_INFINITY
        for (line in lines) {
            val thickness = if (!isVertical) line.bottom - line.top else line.right - line.left
            val padCross = minOf(0.015f, thickness * 0.35f)
            val padAlong = minOf(0.015f, thickness * 0.5f)
            val padX = if (!isVertical) padAlong else padCross
            val padY = if (!isVertical) padCross else padAlong
            if (x < line.left - padX || x > line.right + padX || y < line.top - padY || y > line.bottom + padY) {
                continue
            }
            for (k in 0 until line.glyphs.size) {
                val gIdx = line.glyphs[k]
                val g = sourceGlyphs[gIdx]
                val dx = when {
                    x < g.left -> g.left - x
                    x > g.right -> x - g.right
                    else -> 0f
                }
                val dy = when {
                    y < g.top -> g.top - y
                    y > g.bottom -> y - g.bottom
                    else -> 0f
                }
                val dSq = dx * dx + dy * dy
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestGlyph = gIdx
                }
            }
        }
        return if (bestGlyph >= 0) offsetInGlyph(bestGlyph, x, y) else null
    }

    /** Inclusive cleaned offset range of the sentence containing [offset], or [IntRange.EMPTY]. */
    fun sentence(offset: Int): IntRange {
        if (offset !in text.indices || sentences.isEmpty()) return IntRange.EMPTY
        var lo = 0
        var hi = sentences.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val slot = sentences[mid]
            when {
                offset < slot.rawStart -> hi = mid - 1
                offset >= slot.rawEnd -> lo = mid + 1
                else -> return slot.trimmed
            }
        }
        val prev = sentences.getOrNull(hi)
        val next = sentences.getOrNull(lo)
        return when {
            prev == null -> next?.trimmed ?: IntRange.EMPTY
            next == null -> prev.trimmed
            offset - prev.trimmed.last <= next.trimmed.first - offset -> prev.trimmed
            else -> next.trimmed
        }
    }

    /** Inclusive cleaned offset range of the word containing [offset], or [IntRange.EMPTY]. */
    fun word(offset: Int): IntRange {
        if (offset !in text.indices) return IntRange.EMPTY
        val scope = sentence(offset).takeUnless { it.isEmpty() } ?: (0 until text.length)
        val slice = text.substring(scope)
        val localOffset = (offset - scope.first).coerceIn(0, slice.lastIndex)

        val iterator = BreakIterator.getWordInstance(Locale.ENGLISH)
        iterator.setText(slice)
        val tokens = ArrayList<IntRange>()
        var start = iterator.first()
        while (true) {
            val end = iterator.next()
            if (end == BreakIterator.DONE) break
            if (end > start) tokens.add(start until end)
            start = end
        }
        if (tokens.isEmpty()) return IntRange.EMPTY

        fun isWordToken(r: IntRange): Boolean = r.any { slice[it].isLetterOrDigit() }
        fun isSpaceToken(r: IntRange): Boolean = r.all { StructureCleaner.isEpubSpace(slice[it]) }

        val idx = tokens.indexOfFirst { localOffset in it }
        if (idx < 0) return IntRange.EMPTY
        val current = tokens[idx]
        if (isWordToken(current)) {
            return (scope.first + current.first)..(scope.first + current.last)
        }

        if (!isSpaceToken(current)) {
            var left = idx - 1
            while (left >= 0 && !isSpaceToken(tokens[left])) {
                if (isWordToken(tokens[left])) {
                    val hit = tokens[left]
                    return (scope.first + hit.first)..(scope.first + hit.last)
                }
                left--
            }
            var right = idx + 1
            while (right < tokens.size && !isSpaceToken(tokens[right])) {
                if (isWordToken(tokens[right])) {
                    val hit = tokens[right]
                    return (scope.first + hit.first)..(scope.first + hit.last)
                }
                right++
            }
            return (scope.first + current.first)..(scope.first + current.last)
        }

        var best: IntRange? = null
        var bestDist = Int.MAX_VALUE
        for (token in tokens) {
            if (!isWordToken(token)) continue
            val dist = distanceToRange(localOffset, token)
            if (dist < bestDist) {
                bestDist = dist
                best = token
            }
        }
        if (best != null) return (scope.first + best.first)..(scope.first + best.last)

        var fallback: IntRange? = null
        var fallbackDist = Int.MAX_VALUE
        for (token in tokens) {
            if (isSpaceToken(token)) continue
            val dist = distanceToRange(localOffset, token)
            if (dist < fallbackDist) {
                fallbackDist = dist
                fallback = token
            }
        }
        return fallback?.let { (scope.first + it.first)..(scope.first + it.last) } ?: IntRange.EMPTY
    }

    /** Merged line rectangles covering cleaned offsets in [range], in reading order. */
    fun boxes(range: IntRange): List<PdfGlyph> {
        if (text.isEmpty() || range.isEmpty() || range.last < 0 || range.first >= text.length) {
            return emptyList()
        }
        val start = range.first.coerceAtLeast(0)
        val end = range.last.coerceAtMost(text.lastIndex)

        val result = ArrayList<PdfGlyph>()
        var openLine = -1
        var left = 0f
        var top = 0f
        var right = 0f
        var bottom = 0f
        var minOffset = -1
        var maxOffset = -1

        fun flush() {
            if (openLine < 0) return
            val label = if (minOffset in text.indices && maxOffset in minOffset..text.lastIndex) {
                text.substring(minOffset, maxOffset + 1).trim { StructureCleaner.isEpubSpace(it) }
            } else {
                ""
            }
            result.add(PdfGlyph(label, left, top, right, bottom))
            openLine = -1
        }

        fun includeGlyph(gIdx: Int, offset: Int) {
            if (gIdx < 0 || !hasBox[gIdx]) return
            val lineId = glyphLineId[gIdx]
            if (lineId < 0) return
            val g = sourceGlyphs[gIdx]
            if (openLine != lineId) {
                flush()
                openLine = lineId
                left = g.left
                top = g.top
                right = g.right
                bottom = g.bottom
                minOffset = offset
                maxOffset = offset
            } else {
                if (g.left < left) left = g.left
                if (g.top < top) top = g.top
                if (g.right > right) right = g.right
                if (g.bottom > bottom) bottom = g.bottom
                if (offset < minOffset) minOffset = offset
                if (offset > maxOffset) maxOffset = offset
            }
        }

        for (offset in start..end) {
            if (offset > start) {
                bridgedHyphens[offset]?.let { includeGlyph(it, offset - 1) }
            }
            includeGlyph(charGlyph[offset], offset)
            extraGlyphs[offset]?.forEach { includeGlyph(it, offset) }
        }
        flush()

        if (result.isEmpty()) {
            // Single boxed whitespace selection fallback.
            for (offset in start..end) {
                val gIdx = charGlyph[offset]
                if (gIdx >= 0 && hasBox[gIdx]) {
                    val g = sourceGlyphs[gIdx]
                    result.add(PdfGlyph(text.substring(offset, offset + 1), g.left, g.top, g.right, g.bottom))
                }
            }
        }
        return result
    }

    private fun offsetInGlyph(gIdx: Int, x: Float, y: Float): Int? {
        val start = glyphStart[gIdx]
        val end = glyphEnd[gIdx]
        if (start < 0 || end <= start || start >= text.length) return null
        val count = end - start
        if (count == 1) return start
        val g = sourceGlyphs[gIdx]
        val frac = if (!isVertical) {
            val w = g.right - g.left
            if (w > 0f) ((x - g.left) / w).coerceIn(0f, 0.9999f) else 0f
        } else {
            val h = g.bottom - g.top
            if (h > 0f) {
                val raw = (y - g.top) / h
                (if (reverseReadingAlong) 1f - raw else raw).coerceIn(0f, 0.9999f)
            } else {
                0f
            }
        }
        return (start + (frac * count).toInt()).coerceIn(start, end - 1)
    }

    private fun alongStart(g: PdfGlyph): Float =
        if (!isVertical) g.left else if (!reverseReadingAlong) g.top else -g.bottom

    private fun alongEnd(g: PdfGlyph): Float =
        if (!isVertical) g.right else if (!reverseReadingAlong) g.bottom else -g.top

    private fun alongCenter(g: PdfGlyph): Float = (alongStart(g) + alongEnd(g)) * 0.5f

    private fun alongSize(g: PdfGlyph): Float = alongEnd(g) - alongStart(g)

    private fun crossStart(g: PdfGlyph): Float = if (!isVertical) g.top else g.left

    private fun crossEnd(g: PdfGlyph): Float = if (!isVertical) g.bottom else g.right

    private fun crossCenter(g: PdfGlyph): Float = (crossStart(g) + crossEnd(g)) * 0.5f

    private fun crossSize(g: PdfGlyph): Float = crossEnd(g) - crossStart(g)

    private fun groupLines(glyphs: List<PdfGlyph>): Boolean {
        var sawExplicitNewline = false
        var currentLine: LineInfo? = null
        var prevGlyphIdx = -1
        var intraLineUncertain = false

        for (i in glyphs.indices) {
            val g = glyphs[i]
            val visible = hasVisibleContent(g.text)
            if (!visible) {
                if (containsLineBreak(g.text)) sawExplicitNewline = true
                continue
            }
            if (!hasBox[i]) {
                if (containsLineBreak(g.text)) sawExplicitNewline = true
                continue
            }

            val aStart = alongStart(g)
            val aEnd = alongEnd(g)
            val cStart = crossStart(g)
            val cEnd = crossEnd(g)
            val aSize = aEnd - aStart
            val cSize = cEnd - cStart

            if (g.text.isNotEmpty() && isLineBreak(g.text.first())) sawExplicitNewline = true
            var startNewLine = currentLine == null || sawExplicitNewline
            val active = currentLine
            if (!startNewLine && active != null && prevGlyphIdx >= 0) {
                val prev = glyphs[prevGlyphIdx]
                val thickness = maxOf(active.crossSize, cSize)
                val crossOverlap = minOf(active.crossEnd, cEnd) - maxOf(active.crossStart, cStart)
                val sameCrossBand = crossOverlap > 0f ||
                    abs(crossCenter(g) - active.crossCenter) <= 0.5f * thickness

                if (!sameCrossBand) {
                    startNewLine = true
                } else {
                    val prevAStart = alongStart(prev)
                    val prevAEnd = alongEnd(prev)
                    val alongGap = aStart - prevAEnd
                    val backwardJump = aEnd < prevAStart - 0.5f * thickness ||
                        alongCenter(g) < alongCenter(prev) - maxOf(alongSize(prev), aSize) * 0.75f
                    if (backwardJump) {
                        intraLineUncertain = true
                        startNewLine = true
                    } else if (alongGap > maxOf(0.08f, 4f * thickness)) {
                        startNewLine = true
                    } else if (!isCombiningOnly(g.text)) {
                        val overlapAlong = minOf(prevAEnd, aEnd) - maxOf(prevAStart, aStart)
                        val overlapCross = minOf(crossEnd(prev), cEnd) - maxOf(crossStart(prev), cStart)
                        val minAlong = minOf(alongSize(prev), aSize)
                        val minCross = minOf(crossSize(prev), cSize)
                        if (overlapAlong >= 0.7f * minAlong && overlapCross >= 0.7f * minCross) {
                            intraLineUncertain = true
                        }
                    }
                }
            }

            val targetLine = if (startNewLine || active == null) {
                LineInfo(
                    id = lines.size,
                    left = g.left,
                    top = g.top,
                    right = g.right,
                    bottom = g.bottom,
                    crossStart = cStart,
                    crossEnd = cEnd,
                    alongStart = aStart,
                    alongEnd = aEnd
                ).also {
                    lines.add(it)
                    currentLine = it
                }
            } else {
                active.apply {
                    if (g.left < left) left = g.left
                    if (g.top < top) top = g.top
                    if (g.right > right) right = g.right
                    if (g.bottom > bottom) bottom = g.bottom
                    if (cStart < crossStart) crossStart = cStart
                    if (cEnd > crossEnd) crossEnd = cEnd
                    if (aStart < alongStart) alongStart = aStart
                    if (aEnd > alongEnd) alongEnd = aEnd
                }
            }

            targetLine.glyphs.add(i)
            glyphLineId[i] = targetLine.id
            prevGlyphIdx = i
            sawExplicitNewline = g.text.isNotEmpty() && isLineBreak(g.text.last())
        }
        return intraLineUncertain
    }

    private fun detectLineOrderAmbiguity(): Boolean {
        if (lines.size <= 1) return false

        // 1. Non-monotonic progression along the cross-line axis (column switches, backward jumps).
        var verticalStepSign = 0
        for (i in 1 until lines.size) {
            val prev = lines[i - 1]
            val curr = lines[i]
            val dc = curr.crossCenter - prev.crossCenter
            val tol = 0.5f * maxOf(prev.crossSize, curr.crossSize)
            if (!isVertical) {
                if (dc < -tol) return true
            } else {
                val sign = when {
                    dc > tol -> 1
                    dc < -tol -> -1
                    else -> 0
                }
                if (sign != 0) {
                    if (verticalStepSign == 0) verticalStepSign = sign
                    else if (verticalStepSign != sign) return true
                }
            }
        }

        // 2. Side-by-side or overlapping line segments (columns, split headers, overprints).
        val byCross = lines.sortedBy { it.crossStart }
        for (i in byCross.indices) {
            val a = byCross[i]
            var j = i + 1
            while (j < byCross.size && byCross[j].crossStart < a.crossEnd) {
                val b = byCross[j]
                val crossOverlap = minOf(a.crossEnd, b.crossEnd) - maxOf(a.crossStart, b.crossStart)
                val minCross = minOf(a.crossSize, b.crossSize)
                if (crossOverlap >= 0.4f * minCross) return true
                j++
            }
        }
        return false
    }

    private fun buildCleanedText(glyphs: List<PdfGlyph>): String {
        val out = StringBuilder(glyphs.size)
        var pendingNewlines = 0
        var pendingSpace = false
        var pendingSpaceGlyph = -1
        var lastVisibleLineId = -1
        var lastHyphenGlyph = -1
        var pendingSoftHyphenGlyph = -1

        for (gIdx in glyphs.indices) {
            val raw = glyphs[gIdx].text
            if (raw.isEmpty()) continue
            val expanded = Normalizer.normalize(expandLigatures(raw), Normalizer.Form.NFC)
            val gLine = glyphLineId[gIdx]
            var pos = 0
            while (pos < expanded.length) {
                val ch = expanded[pos]
                pos++
                if (ch == '\uFEFF' || ch == '\u200B') continue
                if (isLineBreak(ch)) {
                    if (ch == '\r' && pos < expanded.length && expanded[pos] == '\n') pos++
                    if (out.isNotEmpty()) pendingNewlines++
                    pendingSpaceGlyph = -1
                    continue
                }
                if (StructureCleaner.isEpubSpace(ch)) {
                    if (out.isNotEmpty()) {
                        pendingSpace = true
                        if (pendingNewlines == 0 && pendingSpaceGlyph < 0 && hasBox[gIdx]) {
                            pendingSpaceGlyph = gIdx
                        }
                    }
                    continue
                }
                if (ch == '\u00AD') {
                    if (out.isNotEmpty()) {
                        pendingSoftHyphenGlyph = gIdx
                        if (glyphStart[gIdx] < 0) {
                            glyphStart[gIdx] = out.length - 1
                            glyphEnd[gIdx] = out.length
                        }
                    }
                    continue
                }

                val visualWrap = lastVisibleLineId >= 0 && gLine >= 0 && gLine != lastVisibleLineId
                val isLineWrap = pendingNewlines == 1 || (pendingNewlines == 0 && visualWrap)

                if (pendingSoftHyphenGlyph >= 0 && isLineWrap && ch.isLetter()) {
                    bridgedHyphens[out.length] = pendingSoftHyphenGlyph
                    pendingNewlines = 0
                    pendingSpace = false
                    pendingSpaceGlyph = -1
                } else if (lastHyphenGlyph >= 0 && isLineWrap && ch.isLowerCase()) {
                    val poppedOffset = out.length - 1
                    out.setLength(poppedOffset)
                    charGlyph.pop()
                    if (glyphEnd[lastHyphenGlyph] == poppedOffset + 1) {
                        if (glyphStart[lastHyphenGlyph] == poppedOffset) {
                            val anchor = (poppedOffset - 1).coerceAtLeast(0)
                            glyphStart[lastHyphenGlyph] = anchor
                            glyphEnd[lastHyphenGlyph] = anchor + 1
                        } else {
                            glyphEnd[lastHyphenGlyph] = poppedOffset
                        }
                    }
                    bridgedHyphens[poppedOffset] = lastHyphenGlyph
                    pendingNewlines = 0
                    pendingSpace = false
                    pendingSpaceGlyph = -1
                } else {
                    if (out.isNotEmpty()) {
                        if (pendingNewlines >= 2) {
                            out.append('\n').append('\n')
                            charGlyph.add(-1)
                            charGlyph.add(-1)
                        } else if (pendingNewlines == 1 || pendingSpace || visualWrap) {
                            val spacePos = out.length
                            out.append(' ')
                            charGlyph.add(pendingSpaceGlyph)
                            if (pendingSpaceGlyph >= 0 && glyphStart[pendingSpaceGlyph] < 0) {
                                glyphStart[pendingSpaceGlyph] = spacePos
                                glyphEnd[pendingSpaceGlyph] = spacePos + 1
                            }
                        }
                    }
                    pendingNewlines = 0
                    pendingSpace = false
                    pendingSpaceGlyph = -1
                }
                pendingSoftHyphenGlyph = -1

                if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt() &&
                    out.isNotEmpty() && charGlyph[out.length - 1] >= 0
                ) {
                    val combined = Normalizer.normalize("${out[out.length - 1]}$ch", Normalizer.Form.NFC)
                    if (combined.length == 1) {
                        val targetOffset = out.length - 1
                        out.setCharAt(targetOffset, combined[0])
                        extraGlyphs.getOrPut(targetOffset) { ArrayList(2) }.add(gIdx)
                        if (glyphStart[gIdx] < 0) {
                            glyphStart[gIdx] = targetOffset
                            glyphEnd[gIdx] = targetOffset + 1
                        }
                        lastHyphenGlyph = -1
                        continue
                    }
                }

                val isHyphenChar = ch == '-' || ch == '\u2010'
                val prevIsLetter = out.isNotEmpty() && out[out.length - 1].isLetter()
                lastHyphenGlyph = if (isHyphenChar && prevIsLetter) gIdx else -1

                val emitPos = out.length
                out.append(ch)
                charGlyph.add(gIdx)
                if (glyphStart[gIdx] < 0) glyphStart[gIdx] = emitPos
                glyphEnd[gIdx] = emitPos + 1
                if (gLine >= 0) lastVisibleLineId = gLine
            }
        }
        return out.toString()
    }

    private fun buildSentences(cleaned: String): List<SentenceSlot> {
        if (cleaned.isEmpty()) return emptyList()
        val result = ArrayList<SentenceSlot>()
        var paraStart = 0
        while (paraStart < cleaned.length) {
            val breakAt = cleaned.indexOf("\n\n", paraStart)
            val paraEnd = if (breakAt < 0) cleaned.length else breakAt
            if (paraEnd > paraStart) {
                val para = cleaned.substring(paraStart, paraEnd)
                val split = SentenceSplitter.splitParagraph(para)
                var cursor = paraStart
                for (entry in split) {
                    val rawStart = cursor
                    val rawEnd = cursor + entry.text.length
                    cursor = rawEnd
                    var trimStart = rawStart
                    var trimEnd = rawEnd - 1
                    while (trimStart <= trimEnd && StructureCleaner.isEpubSpace(cleaned[trimStart])) trimStart++
                    while (trimEnd >= trimStart && StructureCleaner.isEpubSpace(cleaned[trimEnd])) trimEnd--
                    if (trimStart <= trimEnd) {
                        result.add(SentenceSlot(rawStart, rawEnd, trimStart..trimEnd))
                    }
                }
            }
            paraStart = if (breakAt < 0) cleaned.length else breakAt + 2
        }
        return result
    }

    private data class Orientation(val vertical: Boolean, val reverseAlong: Boolean, val mixed: Boolean)

    companion object {
        private fun isValidBox(g: PdfGlyph): Boolean =
            g.left.isFinite() && g.top.isFinite() && g.right.isFinite() && g.bottom.isFinite() &&
                g.right > g.left && g.bottom > g.top

        private fun isLineBreak(ch: Char): Boolean =
            ch == '\n' || ch == '\r' || ch == '\u2028' || ch == '\u2029'

        private fun containsLineBreak(s: String): Boolean {
            for (i in s.indices) if (isLineBreak(s[i])) return true
            return false
        }

        private fun hasVisibleContent(s: String): Boolean {
            for (i in s.indices) {
                val ch = s[i]
                if (ch != '\uFEFF' && ch != '\u200B' && !isLineBreak(ch) && !StructureCleaner.isEpubSpace(ch)) {
                    return true
                }
            }
            return false
        }

        private fun isCombiningOnly(s: String): Boolean {
            if (s.isEmpty()) return false
            for (i in s.indices) {
                if (Character.getType(s[i]) != Character.NON_SPACING_MARK.toInt()) return false
            }
            return true
        }

        private fun expandLigatures(raw: String): String {
            var sb: StringBuilder? = null
            for (i in raw.indices) {
                val replacement = when (raw[i]) {
                    '\uFB00' -> "ff"
                    '\uFB01' -> "fi"
                    '\uFB02' -> "fl"
                    '\uFB03' -> "ffi"
                    '\uFB04' -> "ffl"
                    '\uFB05' -> "st"
                    '\uFB06' -> "st"
                    else -> null
                }
                if (replacement != null) {
                    if (sb == null) {
                        sb = StringBuilder(raw.length + 4)
                        sb.append(raw, 0, i)
                    }
                    sb.append(replacement)
                } else {
                    sb?.append(raw[i])
                }
            }
            return sb?.toString() ?: raw
        }

        private fun distanceToRange(offset: Int, range: IntRange): Int = when {
            offset < range.first -> range.first - offset
            offset > range.last -> offset - range.last
            else -> 0
        }

        private fun detectOrientation(glyphs: List<PdfGlyph>, hasBox: BooleanArray): Orientation {
            var horizVotes = 0
            var vertVotes = 0
            var vertSigned = 0
            var prevIdx = -1
            for (i in glyphs.indices) {
                val g = glyphs[i]
                if (!hasVisibleContent(g.text)) {
                    if (containsLineBreak(g.text)) prevIdx = -1
                    continue
                }
                if (!hasBox[i]) {
                    if (containsLineBreak(g.text)) prevIdx = -1
                    continue
                }
                if (prevIdx >= 0) {
                    val prev = glyphs[prevIdx]
                    val dx = ((g.left + g.right) - (prev.left + prev.right)) * 0.5f
                    val dy = ((g.top + g.bottom) - (prev.top + prev.bottom)) * 0.5f
                    val adx = abs(dx)
                    val ady = abs(dy)
                    if (adx > 0f || ady > 0f) {
                        val overlapY = minOf(prev.bottom, g.bottom) - maxOf(prev.top, g.top)
                        val overlapX = minOf(prev.right, g.right) - maxOf(prev.left, g.left)
                        if (overlapY > 0f && adx >= ady) {
                            horizVotes++
                        } else if (overlapX > 0f && ady > adx) {
                            vertVotes++
                            vertSigned += if (dy >= 0f) 1 else -1
                        }
                    }
                }
                prevIdx = if (g.text.isNotEmpty() && isLineBreak(g.text.last())) -1 else i
            }
            val vertical = (vertVotes > horizVotes && vertVotes >= 2) || (horizVotes == 0 && vertVotes > 0)
            val mixed = horizVotes >= 4 && vertVotes >= 4 &&
                minOf(horizVotes, vertVotes) * 4 >= maxOf(horizVotes, vertVotes)
            return Orientation(vertical = vertical, reverseAlong = vertical && vertSigned < 0, mixed = mixed)
        }
    }
}
