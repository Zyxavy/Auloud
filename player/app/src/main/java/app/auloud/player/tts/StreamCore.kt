package app.auloud.player.tts

import kotlin.math.roundToLong

/**
 * ST2: one streamable sentence (role already resolved by the caller via
 * `isDialogueSpeaker`: `dialogue` speaker reads as [TtsRole.Dialogue],
 * everything else as [TtsRole.Narrator]).
 */
data class StreamSentence(
    val sid: Int,
    val text: String,
    val role: TtsRole,
)

/** One queued utterance: speech or silence. Ids are attempt-scoped. */
sealed interface StreamUtterance {
    val id: String
}

/** Speak [text] with [role] at [volume] (0..1, ST6 calibrates it). */
data class SpeakUtterance(
    override val id: String,
    val sid: Int,
    val text: String,
    val role: TtsRole,
    val volume: Float,
    /** First half of a split sentence: the same sid goes on in the next speak. */
    val isHead: Boolean = false,
    val sentenceOffset: Int = 0,
) : StreamUtterance

/** The active range in the original sentence, with an exclusive end. */
data class StreamTextRange(val sid: Int, val start: Int, val end: Int)

/** Silent pause (rendered-rule length scaled to the live speech rate). */
data class PauseUtterance(
    override val id: String,
    val durationMs: Long,
) : StreamUtterance

/**
 * ST2: queue planner (one core use: next sentences with ids, voice role
 * and volume per sentence, silent pauses).
 *
 * Plans at most [maxSentences] sentences from [startIndex], each with
 * its configured pause (`pausesAfterSid`, absent or non-positive means
 * none), divided by the sentence's live speech rate ([rateFor]) and
 * dropped under [MIN_LIVE_PAUSE_MS]. No pause trails the chapter's last
 * sentence. [splitFirstSentence] speaks a long first sentence as a head
 * plus tail under one sid ([splitFirst]). Pure, no state.
 */
object StreamPlanner {

    /** Sentences planned per chunk (plan decision 2: queue 3-5 ahead). */
    const val QUEUE_AHEAD = 4

    /** Shorter live pauses are dropped: the engine's own ~150 ms inter-utterance gap already covers them. */
    const val MIN_LIVE_PAUSE_MS = 250L

    fun speakId(attempt: Int, sid: Int): String = "s$attempt:$sid"

    fun pauseId(attempt: Int, sid: Int): String = "s$attempt:$sid:p"

    fun headId(attempt: Int, sid: Int): String = "s$attempt:$sid:h"

    /** A first sentence longer than this splits, so speech starts before the whole sentence is synthesized. */
    const val SPLIT_FIRST_OVER_CHARS = 120

    /**
     * [text] as (head, tail) at the last comma, semicolon or dash within
     * [SPLIT_FIRST_OVER_CHARS], else the last space there; null when short
     * or no break sits past the first third.
     */
    fun splitFirst(text: String): Pair<String, String>? {
        if (text.length <= SPLIT_FIRST_OVER_CHARS) return null
        val window = text.take(SPLIT_FIRST_OVER_CHARS + 1)
        val minCut = SPLIT_FIRST_OVER_CHARS / 3
        val cut = window.indices.lastOrNull { i ->
            val c = window[i]
            // "1,000" must not split: a comma or semicolon needs whitespace (or the end) after it.
            c == '\u2013' || c == '\u2014' ||
                ((c == ',' || c == ';') && (i + 1 >= text.length || text[i + 1].isWhitespace()))
        }?.takeIf { it >= minCut }?.plus(1)
            ?: window.lastIndexOf(' ').takeIf { it >= minCut }
            ?: return null
        val head = text.substring(0, cut).trim()
        val tail = text.substring(cut).trim()
        return if (head.isEmpty() || tail.isEmpty()) null else head to tail
    }

    fun plan(
        sentences: List<StreamSentence>,
        startIndex: Int,
        maxSentences: Int = QUEUE_AHEAD,
        attempt: Int = 0,
        volumeFor: (TtsRole) -> Float = { 1.0f },
        pausesAfterSid: Map<Int, Long> = emptyMap(),
        rateFor: (TtsRole) -> Float = { 1.0f },
        splitFirstSentence: Boolean = false,
    ): List<StreamUtterance> {
        require(maxSentences > 0) { "maxSentences must be positive." }
        if (startIndex < 0 || startIndex >= sentences.size) return emptyList()
        val out = mutableListOf<StreamUtterance>()
        var index = startIndex
        var count = 0
        while (index < sentences.size && count < maxSentences) {
            val sentence = sentences[index]
            val volume = volumeFor(sentence.role)
            val split = if (splitFirstSentence && count == 0) splitFirst(sentence.text) else null
            if (split != null) {
                out += SpeakUtterance(
                    headId(attempt, sentence.sid), sentence.sid, split.first, sentence.role, volume,
                    isHead = true,
                    sentenceOffset = sentence.text.indexOfFirst { !it.isWhitespace() }
                )
            }
            out += SpeakUtterance(
                id = speakId(attempt, sentence.sid),
                sid = sentence.sid,
                text = split?.second ?: sentence.text,
                role = sentence.role,
                volume = volume,
                sentenceOffset = if (split == null) 0 else sentence.text.trimEnd().length - split.second.length,
            )
            val pauseMs = livePauseMs(pausesAfterSid[sentence.sid] ?: 0L, rateFor(sentence.role))
            if (pauseMs > 0 && index < sentences.size - 1) {
                out += PauseUtterance(pauseId(attempt, sentence.sid), pauseMs)
            }
            index++
            count++
        }
        return out
    }

    /** [pauseMs] at [rate] (non-positive rates read as 1), or 0 when under [MIN_LIVE_PAUSE_MS]. */
    fun livePauseMs(pauseMs: Long, rate: Float): Long {
        val scaled = (pauseMs / (if (rate > 0f) rate else 1.0f)).roundToLong()
        return if (scaled < MIN_LIVE_PAUSE_MS) 0L else scaled
    }
}

/**
 * ST2: stream core (event reducer plus sid position tracking).
 *
 * One core per chapter; [start] once, then drive it with start/done/
 * error callbacks from the driver. Every method returns the utterances
 * the driver must newly speak (empty means nothing to do). Attempt ids
 * make staleness structural: pause, seek and requeue bump the attempt
 * and drop the old queue, so late callbacks for it are unknown ids and
 * ignored.
 *
 * Rules:
 * - highlight follows the voice: [currentSid] moves on start, and seek and start reset it to null;
 *   done never moves it.
 * - missing done tolerated: starting a new speak supersedes an older
 *   started-but-undone one (its late done is then ignored).
 * - duplicate done ignored (id already removed).
 * - error skips that utterance and continues; [MAX_CONSECUTIVE_ERRORS]
 *   in a row fails the stream; any done resets the count.
 * - pause stops at a sentence boundary: resume restarts the in-progress
 *   sentence, or the next unstarted one when between sentences.
 * - seek restarts audibly at the sid (unknown sids ignored); speed-only
 *   changes use [requeue] (voice/volume changes update [volumes] first,
 *   or rebuild the core, then requeue).
 *
 * Pure Kotlin, no Android: tested against a fake driver (see
 * `StreamCoreTest`). Speed lives in the driver; the core reads it
 * through [rateFor] only to scale pauses at plan time.
 */
class StreamCore(
    private val sentences: List<StreamSentence>,
    var volumes: Map<TtsRole, Float> = mapOf(
        TtsRole.Narrator to 1.0f,
        TtsRole.Dialogue to 1.0f,
    ),
    private val pausesAfterSid: Map<Int, Long> = emptyMap(),
    private val rateFor: (TtsRole) -> Float = { 1.0f },
) {

    enum class Status {
        Idle,
        Playing,
        Paused,
        Done,
        Failed,
    }

    companion object {
        /** Consecutive engine errors that fail the stream. */
        const val MAX_CONSECUTIVE_ERRORS = 3
    }

    var status: Status = Status.Idle
        private set

    /** Sid of the most recently started speak (null before the first). */
    var currentSid: Int? = null
        private set

    var consecutiveErrors: Int = 0
        private set

    private var attempt = 0

    /** Sentence index past the last planned one. */
    private var plannedUpTo = 0

    private var resumeSid: Int? = null
    private var inProgressSid: Int? = null
    private val active = LinkedHashMap<String, StreamUtterance>()
    private val started = mutableSetOf<String>()

    internal val queueHead: StreamUtterance? get() = active.values.firstOrNull()
    internal val headStarted: Boolean get() = queueHead?.id in started

    private fun volumeFor(role: TtsRole): Float = volumes[role] ?: 1.0f

    private fun indexOfSid(sid: Int): Int = sentences.indexOfFirst { it.sid == sid }

    /** [fresh]: a start, seek, resume or requeue, whose long first sentence splits (time to first speech). */
    private fun takePlan(
        index: Int,
        maxSentences: Int = StreamPlanner.QUEUE_AHEAD,
        fresh: Boolean = true,
    ): List<StreamUtterance> {
        if (index < 0 || index >= sentences.size) return emptyList()
        val planned = StreamPlanner.plan(
            sentences, index, maxSentences, attempt, ::volumeFor, pausesAfterSid, rateFor, fresh
        )
        planned.forEach { active[it.id] = it }
        plannedUpTo = index + planned.count { it is SpeakUtterance && !it.isHead }
        return planned
    }

    /**
     * Refill after a completion: top the unstarted speaks back up to
     * [StreamPlanner.QUEUE_AHEAD] sentences ahead (steady shallow queue,
     * decision 2).
     */
    private fun topUp(): List<StreamUtterance> {
        val unstarted = active.values
            .filterIsInstance<SpeakUtterance>()
            .count { it.id !in started }
        val need = (StreamPlanner.QUEUE_AHEAD - unstarted).coerceAtLeast(0)
        if (need == 0) return emptyList()
        return takePlan(plannedUpTo, need, fresh = false)
    }

    private fun finishIfDrained(): Boolean {
        if (active.isEmpty() && plannedUpTo >= sentences.size && status == Status.Playing) {
            status = Status.Done
            return true
        }
        return false
    }

    /** Fresh start at [startSid]; unknown sids return empty, staying Idle. */
    fun start(startSid: Int): List<StreamUtterance> {
        val index = indexOfSid(startSid)
        if (index < 0) return emptyList()
        attempt = 0
        active.clear()
        started.clear()
        consecutiveErrors = 0
        currentSid = null
        inProgressSid = null
        resumeSid = startSid
        status = Status.Playing
        return takePlan(index)
    }

    fun onStart(id: String): Int? {
        if (status != Status.Playing) return null
        val utterance = active[id] ?: return null
        if (!started.add(id)) return null
        if (utterance is SpeakUtterance) {
            // FIFO speech proves every earlier entry passed, even a completely silent callback gap.
            active.keys.takeWhile { it != id }.forEach {
                active.remove(it)
                started.remove(it)
            }
            currentSid = utterance.sid
            inProgressSid = utterance.sid
            return utterance.sid
        }
        return null
    }

    fun onRangeStart(id: String, start: Int, end: Int): StreamTextRange? {
        if (status != Status.Playing || id !in started) return null
        val utterance = active[id] as? SpeakUtterance ?: return null
        if (utterance.sid != inProgressSid || start < 0 || end <= start || end > utterance.text.length) return null
        if (utterance.text[start].isLowSurrogate() || utterance.text[end - 1].isHighSurrogate()) return null
        return StreamTextRange(utterance.sid, utterance.sentenceOffset + start, utterance.sentenceOffset + end)
    }

    /** Returns refill utterances (empty when nothing new to speak). */
    fun onDone(id: String): List<StreamUtterance> {
        if (status != Status.Playing) return emptyList()
        val utterance = active.remove(id) ?: return emptyList()
        started.remove(id)
        if (utterance is SpeakUtterance) {
            consecutiveErrors = 0
            // A finished head leaves its sentence in progress until the tail ends.
            if (!utterance.isHead && inProgressSid == utterance.sid) inProgressSid = null
        }
        val refill = topUp()
        finishIfDrained()
        return refill
    }

    /** Returns refill utterances, or empty when failed/starved. */
    fun onError(id: String, fatal: Boolean = false): List<StreamUtterance> {
        if (status != Status.Playing) return emptyList()
        val utterance = active.remove(id) ?: return emptyList()
        started.remove(id)
        consecutiveErrors++
        if (utterance is SpeakUtterance && !utterance.isHead && inProgressSid == utterance.sid) {
            inProgressSid = null
        }
        if (fatal || consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            status = Status.Failed
            attempt++
            active.clear()
            started.clear()
            return emptyList()
        }
        val refill = if (active.isEmpty()) topUp() else emptyList()
        finishIfDrained()
        return refill
    }

    /**
     * Pause at a sentence boundary. Returns the sid [resume] restarts
     * from (null when nothing was ever planned). Not playing: paused
     * returns its resume sid, anything else returns [currentSid].
     */
    fun pause(): Int? {
        if (status == Status.Paused) return resumeSid
        if (status != Status.Playing) return currentSid
        status = Status.Paused
        attempt++
        active.clear()
        started.clear()
        // OPEN7: before anything starts, keep the start sentence (a
        // mid-chapter start must not resume from the chapter's first).
        resumeSid = inProgressSid
            ?: (if (currentSid == null) resumeSid else null)
            ?: currentSid?.let { sid -> sentences.getOrNull(indexOfSid(sid) + 1)?.sid }
            ?: currentSid
        inProgressSid = null
        return resumeSid
    }

    /** Resume after [pause]; empty unless paused with somewhere to go. */
    fun resume(): List<StreamUtterance> {
        if (status != Status.Paused) return emptyList()
        val sid = resumeSid ?: return emptyList()
        val index = indexOfSid(sid)
        if (index < 0) return emptyList()
        status = Status.Playing
        return takePlan(index)
    }

    /**
     * Seek to [sid], optionally leaving it queued for the next play.
     * Playing or paused only; terminal states need a fresh [start].
     */
    fun seek(sid: Int, play: Boolean = true): List<StreamUtterance> {
        if (status != Status.Playing && status != Status.Paused) return emptyList()
        val index = indexOfSid(sid)
        if (index < 0) return emptyList()
        attempt++
        active.clear()
        started.clear()
        consecutiveErrors = 0
        inProgressSid = null
        // Like start(): nothing of the new attempt has started, so a
        // requeue/pause before the target starts must not use the old sid.
        currentSid = null
        resumeSid = sid
        status = if (play) Status.Playing else Status.Paused
        return if (play) takePlan(index) else emptyList()
    }

    /**
     * Re-plan from the current sentence (speed change; voice/volume
     * changes update [volumes] first). Before the first sentence started,
     * [resumeSid] holds the start sentence: the player drops [start]'s
     * plan and requeues on play. Playing only, else empty.
     */
    fun requeue(): List<StreamUtterance> {
        if (status != Status.Playing) return emptyList()
        val sid = inProgressSid ?: currentSid ?: resumeSid ?: return emptyList()
        val index = indexOfSid(sid)
        if (index < 0) return emptyList()
        attempt++
        active.clear()
        started.clear()
        resumeSid = sid
        return takePlan(index)
    }
}
