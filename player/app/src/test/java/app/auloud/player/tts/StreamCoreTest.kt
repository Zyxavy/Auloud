package app.auloud.player.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ST2: stream core logic against direct calls (the fake driver is these
 * calls: start/done/error in any order the engine may produce).
 *
 * Fixture: 6 alternating-role sentences, pauses after sids 1 (250 ms),
 * 3 (500 ms) and 5 (300 ms). Pure JVM, no Android, no storage.
 */
class StreamCoreTest {

    private fun sentences() = listOf(
        StreamSentence(1, "One.", TtsRole.Narrator),
        StreamSentence(2, "Two?", TtsRole.Dialogue),
        StreamSentence(3, "Three.", TtsRole.Narrator),
        StreamSentence(4, "Four.", TtsRole.Dialogue),
        StreamSentence(5, "Five.", TtsRole.Narrator),
        StreamSentence(6, "Six.", TtsRole.Dialogue),
    )

    private fun pauses() = mapOf(1 to 250L, 3 to 500L, 5 to 300L)

    private fun volumes() = mapOf(TtsRole.Narrator to 1.0f, TtsRole.Dialogue to 0.8f)

    private fun core() = StreamCore(sentences(), volumes(), pauses())

    private fun speaks(plan: List<StreamUtterance>): List<SpeakUtterance> =
        plan.filterIsInstance<SpeakUtterance>()

    @Test
    fun speechRetiresEarlierSilenceEvenWithoutAnyPauseCallbacks() {
        for (pauseStarted in listOf(false, true)) {
            val core = StreamCore(sentences().take(2), pausesAfterSid = pauses())
            val (first, pause, last) = core.start(1)
            core.onStart(first.id)
            core.onDone(first.id)
            if (pauseStarted) core.onStart(pause.id)
            core.onStart(last.id)
            core.onDone(last.id)
            assertEquals(StreamCore.Status.Done, core.status)
            assertTrue(core.onDone(pause.id).isEmpty())
        }
    }

    @Test
    fun startPlansAheadInOrderWithRolesVolumesAndPauses() {
        val plan = core().start(1)
        // 4 sentences ahead: s1 + pause, s2, s3 + pause, s4.
        assertEquals(6, plan.size)
        assertEquals(
            listOf(1, 2, 3, 4),
            speaks(plan).map { it.sid },
        )
        assertEquals("s0:1", plan[0].id)
        assertEquals("s0:1:p", plan[1].id)
        assertEquals(
            listOf(TtsRole.Narrator, TtsRole.Dialogue, TtsRole.Narrator, TtsRole.Dialogue),
            speaks(plan).map { it.role },
        )
        assertEquals(
            listOf(1.0f, 0.8f, 1.0f, 0.8f),
            speaks(plan).map { it.volume },
        )
        assertEquals(250L, (plan[1] as PauseUtterance).durationMs)
        assertEquals(500L, (plan[4] as PauseUtterance).durationMs)
    }

    @Test
    fun unknownStartSidStaysIdle() {
        val core = core()
        assertTrue(core.start(99).isEmpty())
        assertEquals(StreamCore.Status.Idle, core.status)
    }

    @Test
    fun highlightFollowsStartNeverDone() {
        val core = core()
        core.start(1)
        assertEquals(null, core.currentSid)
        core.onStart("s0:1")
        assertEquals(1, core.currentSid)
        core.onDone("s0:1")
        assertEquals(1, core.currentSid)
    }

    @Test
    fun pausedSeekingWaitsForPlayAndKeepsTheLatestTarget() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        core.pause()

        assertTrue(core.seek(2, play = false).isEmpty())
        assertTrue(core.seek(3, play = false).isEmpty())
        assertEquals(StreamCore.Status.Paused, core.status)
        assertEquals(null, core.onStart("s0:2"))

        val first = speaks(core.resume()).first()
        assertEquals(3, first.sid)
        assertEquals(3, core.onStart(first.id))
        assertEquals(null, core.onStart("s0:3"))
    }

    @Test
    fun spokenRangeMapsSplitTailAndIgnoresOldOrInvalidCallbacks() {
        val text = "  " + "Many words fill the opening of the sentence. ".repeat(4) + "The final words.  "
        val core = StreamCore(listOf(StreamSentence(1, text, TtsRole.Narrator)))
        val plan = speaks(core.start(1))
        assertEquals(2, plan.size)
        val (head, tail) = plan
        assertEquals(null, core.onRangeStart(head.id, 0, 4))
        core.onStart(head.id)
        assertEquals(StreamTextRange(1, 2, 6), core.onRangeStart(head.id, 0, 4))
        core.onStart(tail.id)
        val offset = text.lastIndexOf(tail.text)
        assertEquals(StreamTextRange(1, offset, offset + 3), core.onRangeStart(tail.id, 0, 3))
        assertEquals(null, core.onRangeStart(head.id, 0, 4))
        assertEquals(null, core.onRangeStart(tail.id, 0, tail.text.length + 1))
        core.pause()
        assertEquals(null, core.onRangeStart(tail.id, 0, 3))
    }

    @Test
    fun doneRefillsOneSentenceAhead() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        val refill = core.onDone("s0:1")
        // s5 plus its pause; s6 waits for the next done.
        assertEquals(listOf(5), speaks(refill).map { it.sid })
        assertEquals("s0:5", refill[0].id)
        assertEquals(300L, (refill[1] as PauseUtterance).durationMs)
    }

    @Test
    fun duplicateDoneIgnored() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        core.onDone("s0:1")
        assertTrue(core.onDone("s0:1").isEmpty())
        // No double advance: the next refill still starts at s6.
        core.onStart("s0:2")
        val refill = core.onDone("s0:2")
        assertEquals(listOf(6), speaks(refill).map { it.sid })
    }

    @Test
    fun staleEventsAfterPauseIgnored() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        assertEquals(1, core.pause())
        assertTrue(core.onDone("s0:1").isEmpty())
        core.onStart("s0:2")
        assertEquals(1, core.currentSid)
        val resumed = core.resume()
        assertEquals(listOf(1, 2, 3, 4), speaks(resumed).map { it.sid })
        assertEquals("s1:1", resumed[0].id)
    }

    @Test
    fun missingDoneToleratedLateDoneIgnored() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        // Engine skips s1's done and starts s2: highlight follows.
        core.onStart("s0:2")
        assertEquals(2, core.currentSid)
        assertTrue(core.onDone("s0:1").isEmpty())
        assertEquals(2, core.currentSid)
        val refill = core.onDone("s0:2")
        // s1 never completed, so two slots are free: s5 plus s6.
        assertEquals(listOf(5, 6), speaks(refill).map { it.sid })
    }

    @Test
    fun errorSkipsSentenceAndResetsOnSuccess() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        assertTrue(core.onError("s0:1").isEmpty())
        assertEquals(1, core.consecutiveErrors)
        // s1 skipped: the queue continues, highlight still on s1 until
        // the next voice starts.
        core.onStart("s0:2")
        assertEquals(2, core.currentSid)
        core.onDone("s0:2")
        assertEquals(0, core.consecutiveErrors)
    }

    @Test
    fun fatalOutputErrorStopsOnlyTheActiveAttempt() {
        val core = core()
        core.start(1)
        core.seek(2)
        core.onError("s0:1", fatal = true)
        assertEquals(StreamCore.Status.Playing, core.status)
        core.onError("s1:2", fatal = true)
        assertEquals(StreamCore.Status.Failed, core.status)
        assertEquals(null, core.onStart("s1:3"))
    }

    @Test
    fun threeConsecutiveErrorsFail() {
        val core = core()
        core.start(1)
        core.onError("s0:1")
        core.onError("s0:1:p")
        assertTrue(core.onError("s0:2").isEmpty())
        assertEquals(StreamCore.Status.Failed, core.status)
        assertTrue(core.onDone("s0:3").isEmpty())
        assertTrue(core.seek(1).isEmpty())
    }

    @Test
    fun seekRestartsAtSidAndInvalidatesOld() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        core.onDone("s0:1")
        val jumped = core.seek(4)
        assertEquals(listOf(4, 5, 6), speaks(jumped).map { it.sid })
        assertEquals("s1:4", jumped[0].id)
        assertTrue(core.onDone("s0:2").isEmpty())
        core.onStart("s1:4")
        assertEquals(4, core.currentSid)
    }

    @Test
    fun unknownSeekIgnored() {
        val core = core()
        core.start(1)
        assertTrue(core.seek(99).isEmpty())
        assertEquals(StreamCore.Status.Playing, core.status)
        core.onStart("s0:1")
        assertEquals(1, core.currentSid)
    }

    @Test
    fun requeueRestartsCurrentSentenceMidSpeech() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        val requeued = core.requeue()
        assertEquals(listOf(1, 2, 3, 4), speaks(requeued).map { it.sid })
        assertEquals("s1:1", requeued[0].id)
        assertTrue(core.onDone("s0:1").isEmpty())
    }

    @Test
    fun requeueAfterSeekReplansFromTheSeekTarget() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        core.onDone("s0:1")
        val jumped = core.seek(4)
        assertEquals(listOf(4, 5, 6), speaks(jumped).map { it.sid })
        // Tap-to-jump seeks and then plays; a play that reaches
        // requeue() before the target started must stay on the target,
        // not fall back to the pre-seek sentence (stale highlight).
        assertEquals(listOf(4, 5, 6), speaks(core.requeue()).map { it.sid })
    }

    @Test
    fun pauseAfterSeekBeforeTargetStartsResumesAtTarget() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        core.onDone("s0:1")
        core.seek(4)
        assertEquals(4, core.pause())
        assertEquals(listOf(4, 5, 6), speaks(core.resume()).map { it.sid })
    }

    @Test
    fun requeueBeforeFirstSentenceReplansFromStartSid() {
        val core = core()
        val initial = core.start(3)
        // StreamPlayer.load() drops start()'s plan; play() calls requeue().
        val requeued = core.requeue()
        assertEquals(speaks(initial).map { it.sid }, speaks(requeued).map { it.sid })
        assertEquals("s1:3", requeued[0].id)
        assertEquals(StreamCore.Status.Playing, core.status)
    }

    @Test
    fun pauseBeforeFirstSentenceKeepsTheStartSid() {
        val core = core()
        core.start(3)
        assertEquals(3, core.pause())
        assertEquals(listOf(3, 4, 5, 6), speaks(core.resume()).map { it.sid })
    }

    @Test
    fun pauseMidSentenceResumesSameSentence() {
        val core = core()
        core.start(1)
        core.onStart("s0:2")
        assertEquals(2, core.pause())
        val resumed = core.resume()
        assertEquals(2, speaks(resumed)[0].sid)
    }

    @Test
    fun pauseBetweenSentencesResumesNext() {
        val core = core()
        core.start(1)
        core.onStart("s0:1")
        core.onDone("s0:1")
        assertEquals(2, core.pause())
        val resumed = core.resume()
        assertEquals(listOf(2, 3, 4, 5), speaks(resumed).map { it.sid })
    }

    @Test
    fun pauseBetweenSentencesAfterSeekResumesAfterCurrent() {
        val core = core()
        core.start(1)
        core.seek(4)
        core.onStart("s1:4")
        core.onDone("s1:4")
        assertEquals(5, core.pause())
        assertEquals(listOf(5, 6), speaks(core.resume()).map { it.sid })
    }

    @Test
    fun pauseBetweenSentencesAfterMidChapterStartResumesAfterCurrent() {
        val core = core()
        core.start(3)
        core.onStart("s0:3")
        core.onDone("s0:3")
        assertEquals(4, core.pause())
        assertEquals(listOf(4, 5, 6), speaks(core.resume()).map { it.sid })
    }

    @Test
    fun noPauseAfterLastSentence() {
        val core = core()
        val plan = core.start(5)
        assertEquals(listOf(5, 6), speaks(plan).map { it.sid })
        assertEquals(3, plan.size)
        assertEquals("s0:5:p", plan[1].id)
    }

    @Test
    fun fullChapterEndsDone() {
        val core = core()
        val worklist = core.start(1).toMutableList()
        val sids = mutableListOf<Int>()
        while (worklist.isNotEmpty() && core.status == StreamCore.Status.Playing) {
            val next = worklist.removeAt(0)
            if (next is SpeakUtterance) {
                core.onStart(next.id)
                sids += next.sid
            }
            worklist += core.onDone(next.id)
        }
        assertTrue(worklist.isEmpty())
        assertEquals(StreamCore.Status.Done, core.status)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), sids)
        assertEquals(6, core.currentSid)
    }

    @Test
    fun livePausesScaleWithSpeechRateAndShortOnesDrop() {
        val plan = StreamCore(sentences(), volumes(), pauses(), rateFor = { 2.0f }).start(1)
        // 250/2 = 125 ms is under the engine's own gap: dropped. 500/2 stays.
        assertEquals(
            listOf("s0:1", "s0:2", "s0:3", "s0:3:p", "s0:4"),
            plan.map { it.id },
        )
        assertEquals(250L, (plan[3] as PauseUtterance).durationMs)
    }

    @Test
    fun livePauseUsesTheRateOfTheSentenceBeforeIt() {
        val rates = mapOf(TtsRole.Narrator to 1.0f, TtsRole.Dialogue to 1.6f)
        val plan = StreamCore(
            sentences(), volumes(), mapOf(1 to 500L, 2 to 500L), rateFor = { rates.getValue(it) }
        ).start(1)
        val pausesById = plan.filterIsInstance<PauseUtterance>().associate { it.id to it.durationMs }
        assertEquals(mapOf("s0:1:p" to 500L, "s0:2:p" to 313L), pausesById)
    }

    @Test
    fun requeueReplansPausesAtTheNewRate() {
        var rate = 1.0f
        val core = StreamCore(sentences(), volumes(), pauses(), rateFor = { rate })
        core.start(1)
        core.onStart("s0:1")
        rate = 0.5f
        val requeued = core.requeue()
        assertEquals(500L, (requeued[1] as PauseUtterance).durationMs)
    }

    @Test
    fun noLivePauseAfterLastSentenceEvenWhenSlowed() {
        val plan = StreamCore(sentences(), volumes(), mapOf(6 to 500L), rateFor = { 0.5f }).start(5)
        assertEquals(listOf("s0:5", "s0:6"), plan.map { it.id })
    }

    @Test
    fun commaInsideANumberNeverSplits() {
        val text = "x".repeat(50) + " 1,000,000 " + "y".repeat(40) + " tail words here to pass the limit okay"
        assertTrue(text.length > 120)
        val (head, tail) = StreamPlanner.splitFirst(text)!!
        assertEquals(text, head + " " + tail)
        assertTrue(!head.endsWith("1,") && !head.endsWith("1,000,"))
    }

    @Test
    fun commaFollowedByWhitespaceStillSplits() {
        val text = "a".repeat(60) + ", " + "b".repeat(30) + " " + "c".repeat(40)
        assertEquals("a".repeat(60) + "," , StreamPlanner.splitFirst(text)!!.first)
    }

    @Test
    fun livePauseAtExactlyTheThresholdIsKept() {
        assertEquals(250L, StreamPlanner.livePauseMs(250L, 1.0f))
        assertEquals(0L, StreamPlanner.livePauseMs(249L, 1.0f))
    }

    @Test
    fun nonPositiveRateReadsAsOneNotDivideByZero() {
        assertEquals(500L, StreamPlanner.livePauseMs(500L, 0f))
        assertEquals(500L, StreamPlanner.livePauseMs(500L, -2f))
    }

    @Test
    fun headErrorKeepsTheTailAndTheHighlightAndCountsOneError() {
        val core = longCore()
        core.start(1)
        // The head fails before it starts: the tail is still queued and plays.
        assertTrue(core.onError("s0:1:h").isEmpty())
        assertEquals(StreamCore.Status.Playing, core.status)
        assertEquals(1, core.consecutiveErrors)
        assertEquals(null, core.currentSid)
        core.onStart("s0:1")
        assertEquals(1, core.currentSid)
        core.onDone("s0:1")
        assertEquals(0, core.consecutiveErrors)
        // The failed head left the sentence in progress; pause after the tail's end resumes at the next one.
        assertEquals(2, core.pause())
    }

    // 166 chars; the last break at or before char 120 is the comma after "foolishness".
    private val longFirst =
        "It was the best of times, it was the worst of times, it was the age of wisdom, " +
            "it was the age of foolishness; it was the epoch of belief and the epoch of incredulity."
    private val longHead = "It was the best of times, it was the worst of times, it was the age of wisdom, " +
        "it was the age of foolishness;"
    private val longTail = "it was the epoch of belief and the epoch of incredulity."

    private fun longSentences() = listOf(StreamSentence(1, longFirst, TtsRole.Narrator)) + sentences().drop(1)

    private fun longCore() = StreamCore(longSentences(), volumes(), pauses())

    @Test
    fun longFirstSentenceSplitsAtANaturalBreakUnderOneSid() {
        val plan = longCore().start(1)
        assertEquals(listOf("s0:1:h", "s0:1", "s0:1:p", "s0:2", "s0:3", "s0:3:p", "s0:4"), plan.map { it.id })
        val (head, tail) = speaks(plan).take(2)
        assertEquals(longHead, head.text)
        assertEquals(longTail, tail.text)
        assertEquals(listOf(1, 1), listOf(head.sid, tail.sid))
    }

    @Test
    fun longFirstSentenceWithoutPunctuationSplitsAtAWordBoundary() {
        val words = (1..40).joinToString(" ") { "word" }
        val plan = StreamCore(listOf(StreamSentence(1, words, TtsRole.Narrator))).start(1)
        val (head, tail) = speaks(plan)
        assertTrue(head.text.length <= 120)
        assertEquals(words, head.text + " " + tail.text)
    }

    @Test
    fun onlyTheFirstQueuedSentenceSplits() {
        val sentences = sentences().take(4) + StreamSentence(5, longFirst, TtsRole.Narrator)
        val core = StreamCore(sentences)
        core.start(1)
        core.onStart("s0:1")
        val refill = core.onDone("s0:1")
        assertEquals(listOf("s0:5"), refill.map { it.id })
    }

    @Test
    fun splitHalvesKeepHighlightAndRefillAccounting() {
        val core = longCore()
        core.start(1)
        core.onStart("s0:1:h")
        assertEquals(1, core.currentSid)
        // The tail is still unstarted, so the queue is full: no refill yet.
        assertTrue(core.onDone("s0:1:h").isEmpty())
        core.onStart("s0:1")
        assertEquals(1, core.currentSid)
        assertEquals(listOf("s0:5", "s0:5:p"), core.onDone("s0:1").map { it.id })
    }

    @Test
    fun pauseDuringTheFirstHalfResumesTheWholeSentenceSplitAgain() {
        val core = longCore()
        core.start(1)
        core.onStart("s0:1:h")
        assertEquals(1, core.pause())
        assertTrue(core.onDone("s0:1:h").isEmpty())
        val resumed = core.resume()
        assertEquals(listOf("s1:1:h", "s1:1"), resumed.take(2).map { it.id })
    }

    @Test
    fun pauseBetweenTheHalvesResumesTheSameSentence() {
        val core = longCore()
        core.start(1)
        core.onStart("s0:1:h")
        core.onDone("s0:1:h")
        assertEquals(1, core.pause())
        assertEquals(1, speaks(core.resume()).first().sid)
    }

    @Test
    fun seekAndRequeueSplitALongTargetAndOldHalvesGoStale() {
        val core = StreamCore(sentences().take(3) + StreamSentence(4, longFirst, TtsRole.Dialogue))
        core.start(1)
        core.onStart("s0:1")
        assertEquals(listOf("s1:4:h", "s1:4"), core.seek(4).map { it.id })
        core.onStart("s1:4:h")
        val requeued = core.requeue()
        assertEquals(listOf("s2:4:h", "s2:4"), requeued.map { it.id })
        assertTrue(core.onDone("s1:4:h").isEmpty())
        core.onStart("s2:4:h")
        core.onDone("s2:4:h")
        core.onStart("s2:4")
        core.onDone("s2:4")
        assertEquals(StreamCore.Status.Done, core.status)
    }

    @Test
    fun fullChapterWithSplitFirstSentenceEndsDone() {
        val core = longCore()
        val worklist = core.start(1).toMutableList()
        val sids = mutableListOf<Int>()
        while (worklist.isNotEmpty() && core.status == StreamCore.Status.Playing) {
            val next = worklist.removeAt(0)
            if (next is SpeakUtterance) {
                core.onStart(next.id)
                sids += next.sid
            }
            worklist += core.onDone(next.id)
        }
        assertEquals(StreamCore.Status.Done, core.status)
        assertEquals(listOf(1, 1, 2, 3, 4, 5, 6), sids)
    }

    @Test
    fun defaultVolumesAreFull() {
        val plan = StreamCore(sentences()).start(1)
        assertTrue(speaks(plan).all { it.volume == 1.0f })
    }

    @Test
    fun requeueAndSeekNeedActiveStream() {
        val core = core()
        assertTrue(core.requeue().isEmpty())
        assertTrue(core.seek(1).isEmpty())
        assertTrue(core.resume().isEmpty())
    }
}
