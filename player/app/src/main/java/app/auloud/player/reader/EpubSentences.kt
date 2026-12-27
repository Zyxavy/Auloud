package app.auloud.player.reader

import app.auloud.player.bundle.Sentence
import org.jsoup.nodes.Document
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor

internal data class EpubRange(val sid: Int, val start: Int, val end: Int)

private fun String.searchText() = buildString {
    for (ch in this@searchText) if (ch.isLetterOrDigit()) append(ch.lowercaseChar())
}

private fun Document.readingNodes(): List<TextNode> = buildList {
    body().traverse(object : NodeVisitor {
        override fun head(node: Node, depth: Int) {
            if (node is TextNode) add(node)
        }
    })
}

/** Advance only after a hit, so identical lines get distinct anchors, including across spine files. */
internal fun epubRanges(
    sentences: List<Sentence>,
    sections: Sequence<String>
): Map<Int, List<EpubRange>> {
    val lines = sentences.map { it.text.searchText() }
    val result = mutableMapOf<Int, List<EpubRange>>()
    var next = 0
    for ((index, raw) in sections.withIndex()) {
        val text = epubDocument(raw).readingNodes().joinToString("") { it.wholeText }.searchText()
        val ranges = mutableListOf<EpubRange>()
        // Match opening context before falling back to individual lines. This skips
        // a heading or running header repeating the first words of the narration.
        val opening = lines.subList(next, minOf(next + 4, lines.size))
        var cursor = (opening.size downTo 2).firstNotNullOfOrNull { length ->
            text.indexOf(opening.take(length).joinToString("")).takeIf { it >= 0 }
        } ?: 0
        for (i in next until lines.size) {
            // Allow a few rewritten or missing lines without jumping into a later section.
            if (i - next > 4 || cursor >= text.length) break
            val line = lines[i]
            if (line.isEmpty()) continue
            val start = text.indexOf(line, cursor)
            if (start < 0) continue
            cursor = start + line.length
            ranges += EpubRange(sentences[i].sid, start, cursor)
            next = i + 1
        }
        if (ranges.isNotEmpty()) result[index] = ranges
        if (next == lines.size) break
    }
    return result
}

internal fun Document.markSentences(ranges: List<EpubRange>) {
    if (ranges.isEmpty()) return
    val css = StringBuilder("""
        span.auloud-line { scroll-margin-top: 28vh }
        span.auloud-line:target { background: #FFE082 !important; color: #201A07 !important }
    """)
    var lastContinuation: Int? = null
    var offset = 0
    var index = 0
    for (node in readingNodes()) {
        if (index >= ranges.size) break
        val text = node.wholeText
        val positions = IntArray(text.length)
        var size = 0
        for (i in text.indices) if (text[i].isLetterOrDigit()) positions[size++] = i
        val continuation = ranges[index].takeIf { it.start < offset }?.sid
        val pieces = mutableListOf<EpubRange>()
        if (size == 0) continue
        while (index < ranges.size && ranges[index].start < offset + size) {
            val range = ranges[index]
            val start = positions[maxOf(0, range.start - offset)]
            val end = positions[minOf(size, range.end - offset) - 1] + 1
            val id = "auloud-${range.sid}"
            if (range.start < offset && lastContinuation != range.sid) {
                lastContinuation = range.sid
                css.append("body:has(#$id:target) .extra-$id{background:#FFE082!important;color:#201A07!important}")
            }
            pieces += range.copy(start = start, end = end)
            if (range.end > offset + size) break
            index++
        }
        // Split backwards so earlier offsets still refer to the original text node.
        for (piece in pieces.asReversed()) {
            if (piece.end < node.wholeText.length) node.splitText(piece.end)
            val part = if (piece.start == 0) node else node.splitText(piece.start)
            val id = "auloud-${piece.sid}"
            val attr = if (piece.sid == continuation) "class='extra-$id'" else "id='$id' class='auloud-line'"
            part.wrap("<span $attr></span>")
        }
        offset += size
    }
    head().appendElement("style").appendText(css.toString())
}
