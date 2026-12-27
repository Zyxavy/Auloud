package app.auloud.player.playback

import app.auloud.player.reader.PdfSelection
import app.auloud.player.tts.StreamSentence
import app.auloud.player.tts.TtsRole
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Sids are local to one physical page. The same ranges drive speech and highlighting. */
internal class PdfSpeechPage private constructor(
    val text: String,
    val ranges: List<IntRange>,
    val selectionOnly: Boolean = false
) {
    val sentences = ranges.mapIndexed { index, range ->
        StreamSentence(index + 1, text.substring(range), TtsRole.Narrator)
    }

    fun sidAt(offset: Int): Int? = ranges.indexOfFirst { offset in it }.takeIf { it >= 0 }?.plus(1)

    fun matchesRecord(record: PdfSpeechResumeRecord): Boolean {
        if (record.sid !in 1..ranges.size) return false
        if (record.rangeStart < 0 || record.rangeEnd < record.rangeStart) return false
        val actualRange = ranges[record.sid - 1]
        if (actualRange != record.rangeStart..record.rangeEnd) return false
        if (actualRange.first < 0 || actualRange.last >= text.length) return false
        if (sentences.getOrNull(record.sid - 1)?.sid != record.sid) return false
        val sentence = text.substring(actualRange)
        if (sentence.isBlank()) return false
        return sha256Hex(text) == record.pageHash && sha256Hex(sentence) == record.sentenceHash
    }

    companion object {
        /** An explicit excerpt has no library position and must never advance into another page. */
        fun excerpt(selection: PdfSelection, range: IntRange): PdfSpeechPage? {
            if (range.isEmpty() || range.first < 0 || range.last > selection.text.lastIndex) return null
            val text = selection.text.substring(range)
            if (text.isBlank()) return null
            val spans = selection.sentenceRanges.mapNotNull {
                val start = maxOf(it.first, range.first)
                val end = minOf(it.last, range.last)
                if (start > end) null else (start - range.first)..(end - range.first)
            }
            return PdfSpeechPage(text, spans.ifEmpty { listOf(text.indices) }, selectionOnly = true)
        }

        fun from(selection: PdfSelection): PdfSpeechPage? {
            if (selection.text.isBlank()) return null
            val ranges = selection.sentenceRanges
            if (ranges.isEmpty()) throw IOException("No sentence positions available.")
            return PdfSpeechPage(selection.text, ranges)
        }
    }
}

internal data class PdfSpeaking(
    val page: Int, val sid: Int, val text: String, val range: IntRange,
    // Imported streams keep the sentence's leading spaces in UTF-16 callback offsets.
    val leadingSpaces: Int = 0
)

/** One selected page and at most one speculative page. Only a service callback can publish a sid. */
internal class PdfSpeechRequest(
    val id: String,
    val page: Int,
    val sid: Int,
    val pageCount: Int,
    initial: PdfSpeechPage,
    private val extract: suspend (Int) -> PdfSpeechPage?
) {
    val selectionOnly = initial.selectionOnly
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var ahead: Pair<Int, Deferred<PdfSpeechPage?>>? = null
    @Volatile private var current: Pair<Int, PdfSpeechPage?> = page to initial

    init {
        require(page in 1..pageCount && sid in 1..initial.sentences.size)
        require(!selectionOnly || pageCount == 1)
    }

    suspend fun load(page: Int): PdfSpeechPage? = lock.withLock {
        require(page in 1..pageCount)
        scope.ensureActive()
        val previous = current
        if (previous.first != page) {
            val queued = ahead
            ahead = null
            val work = if (queued?.first == page) queued.second else {
                queued?.second?.cancelAndJoin()
                scope.async { extract(page) }
            }
            val next = try {
                work.await()
            } finally {
                // A cancelled seek must not leave an untracked extraction in flight.
                work.cancel()
            }
            scope.ensureActive()
            current = page to next
        }
        if (page < pageCount && ahead == null) {
            ahead = page + 1 to scope.async { extract(page + 1) }
        }
        current.second
    }

    fun audible(page: Int, sid: Int, text: String): PdfSpeaking? {
        val (number, content) = current
        if (page != number || content == null || content.text != text) return null
        val range = content.ranges.getOrNull(sid - 1) ?: return null
        return PdfSpeaking(page, sid, text, range)
    }

    fun close() = scope.cancel()
}
