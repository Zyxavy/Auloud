package app.auloud.player.reader

import app.auloud.player.bundle.Block

/**
 * RA2: time-to-sentence lookup for one loaded chapter.
 *
 * Built once per chapter load from its blocks: a sorted `(start_ms, sid)`
 * array for binary search plus a sid-to-location table. Pure Kotlin, no
 * Android dependencies, safe to call from any thread (immutable after
 * construction).
 *
 * Lookup rule (spec section 6: gaps allowed, ends exclusive): the current
 * sentence is the last one whose `start_ms <= pos`, so a position inside a
 * gap keeps the previous highlight. Before the first start the answer is
 * the first sentence; an empty chapter answers `null` everywhere.
 *
 * IN1 (spec 2.0): unrendered sentences carry no `start_ms` (null) and are
 * skipped by the time tables, so `size` counts timed sentences only and
 * `startMsOf` answers `null` for untimed sids (same as unknown sids).
 * Rendered chapters behave exactly as before. The sid-based reader for
 * unrendered books arrives in IN9.
 */
class SentenceIndex(blocks: List<Block>) {

    /** Where a sentence lives: block index + position inside that block. */
    data class SentenceLocation(val blockIndex: Int, val indexInBlock: Int)

    private val starts: LongArray
    private val sids: IntArray
    private val startsBySid: Map<Int, Long>
    private val locations: Map<Int, SentenceLocation>

    /** Sentences in time order (empty when the chapter has none). */
    val size: Int
        get() = sids.size

    init {
        val flat = blocks.flatMapIndexed { blockIndex, block ->
            block.sentences.mapIndexedNotNull { indexInBlock, sentence ->
                val start = sentence.startMs ?: return@mapIndexedNotNull null
                Triple(start, sentence.sid, SentenceLocation(blockIndex, indexInBlock))
            }
        }.sortedWith(compareBy({ it.first }, { it.second }))
        starts = LongArray(flat.size) { flat[it].first }
        sids = IntArray(flat.size) { flat[it].second }
        startsBySid = flat.associate { it.second to it.first }
        locations = flat.associate { it.second to it.third }
    }

    /**
     * Sid visible at [positionMs], or `null` when the chapter has no
     * sentences. Never throws for negative or past-the-end positions.
     */
    fun currentSid(positionMs: Long): Int? {
        if (sids.isEmpty()) return null
        var low = 0
        var high = sids.size - 1
        var answer = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= positionMs) {
                answer = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        // No start <= pos (before the first): highlight the first sentence.
        return if (answer < 0) sids[0] else sids[answer]
    }

    /** Media time a sentence starts at, or `null` for an unknown sid. */
    fun startMsOf(sid: Int): Long? = startsBySid[sid]

    /** Block location of a sentence, or `null` for an unknown sid. */
    fun locationOf(sid: Int): SentenceLocation? = locations[sid]
}

/**
 * Sid to block location for every sentence, timed or not. [SentenceIndex]
 * skips untimed (unrendered) sentences by design, so the reader's scroll
 * and back-to-now rules use this instead.
 */
fun blockLocations(blocks: List<Block>): Map<Int, SentenceIndex.SentenceLocation> {
    val map = HashMap<Int, SentenceIndex.SentenceLocation>()
    blocks.forEachIndexed { blockIndex, block ->
        block.sentences.forEachIndexed { indexInBlock, sentence ->
            map[sentence.sid] = SentenceIndex.SentenceLocation(blockIndex, indexInBlock)
        }
    }
    return map
}
