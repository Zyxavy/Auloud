package app.auloud.player.reader

import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.ChapterTextPdfForm
import app.auloud.player.bundle.ChapterTextUnavailable
import app.auloud.player.bundle.Sentence
import app.auloud.player.data.ProgressRepository
import app.auloud.player.storage.BundleStorage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * IN9: sid-based reader for unrendered (2.0 `none`/`partial`) books.
 *
 * There is no audio, so there is no playback flow, no ticker and no
 * millisecond seek: the position is chapter index + sentence sid (spec
 * section 8), saved through the existing [ProgressRepository] path with
 * `positionMs` 0 and the sid in `sentenceSid` (the IN1 column). Timed
 * position code never runs here; [SentenceIndex] is not built (it skips
 * untimed sentences by design).
 *
 * Behavior:
 *
 * - Open restores the saved chapter + sid; a saved sid missing from the
 *   chapter (re-imported or changed book) falls back to the chapter start
 *   via [restoreReadingSid], never null when sentences exist.
 * - [jumpToChapter] validates with [coerceChapterJump] (out-of-range is a
 *   no-op) and loads the chapter start, saving it on success. Failures
 *   keep the error state and do not overwrite the last good position.
 *   [nextChapter] and [previousChapter] step through it (ends no-op).
 * - [onSentenceTap] moves the reading position immediately when no live
 *   voice is attached (there is no audio to lose) and saves it; with a
 *   live voice it arms the same confirm prompt as the rendered reader
 *   ([confirmTapJump]/[dismissTapJump]), so an accidental tap never moves
 *   the stream. Unknown sids are ignored. [onTopVisibleSid] debounces rapid
 *   scroll reports and settles the last one the same way, but only while
 *   Detached (a user scroll): while Following, the voice or a tap leads.
 * - Follow reuses the shared machine: manual scroll detaches, back-to-now,
 *   chapter changes and confirmed jumps re-attach. A live jump re-attaches
 *   only when the voice actually reaches the tapped sentence (the restart
 *   takes time, and scrolling to the old spot first would be a visible
 *   double jump).
 * - The voice leads across chapter ends: a service chapter advance loads
 *   the new chapter's text here with no command back (it is already
 *   there), so highlight and text keep going ReadEra-style, including
 *   after screen-off returns.
 *
 * The ViewModel owns its coroutines (a [SupervisorJob] over [dispatcher]);
 * call [clear] when the screen is disposed, like `ViewModel.onCleared`.
 *
 * API 24 safe: coroutines only. No Android classes: plain JVM tests
 * construct this directly, and any `android.*` import breaks them
 * (framework stubs throw), so timing logs live in the screens instead.
 */
class UnrenderedReaderViewModel(
    private val bookId: String,
    private val storage: BundleStorage,
    private val textPathForChapter: (Int) -> String?,
    private val chapterCount: Int,
    private val progress: ProgressRepository,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val debounceMs: Long = READ_SETTLE_MS,
    /**
     * ST5: live audio attachment (null = read-only, exactly as before).
     * The voice position flows into [UnrenderedReaderState.liveSid];
     * taps and chapter jumps drive the stream through it.
     */
    private val live: LiveStream? = null,
    /**
     * True while this book may still be importing (the hub wires the
     * import marker here): a missing chapter then reads as preparing
     * with a retry, never as a dead end.
     */
    private val isImporting: () -> Boolean = { false },
) {

    private val _state = MutableStateFlow(
        UnrenderedReaderState(chapterCount = chapterCount, isTextLoading = chapterCount > 0)
    )
    val state: StateFlow<UnrenderedReaderState> = _state

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var loadJob: Job? = null
    private var settleJob: Job? = null
    /**
     * ST7-fix: tapped sid whose voice restart is in flight. The follow
     * state re-attaches when [live] reports this sid, not at confirm time:
     * the old sentence stays highlighted until the stream restarts.
     */
    @Volatile
    private var pendingFollowSid: Int? = null

    init {
        live?.let { stream ->
            scope.launch {
                stream.sid.collect { sid ->
                    // ST7-fix: a confirmed tap re-attaches follow once the
                    // restarted voice reaches the tapped sentence.
                    val reached = sid != null && sid == pendingFollowSid
                    if (reached) pendingFollowSid = null
                    // update{}: this runs on the VM dispatcher while the UI
                    // writes from Main; a plain read-copy-write lost updates
                    // (a stale liveSid written back over the new one).
                    _state.update { current ->
                        current.copy(
                            liveSid = sid,
                            // Keep the position in step with the voice (memory only,
                            // no save): stopping it must not snap back to a stale sid.
                            currentSid = sid ?: current.currentSid,
                            follow = if (reached) {
                                reduceFollow(current.follow, FollowEvent.TextJump)
                            } else {
                                current.follow
                            }
                        )
                    }
                }
            }
            // The voice leads across chapter ends (ReadEra-style follow):
            // a new service chapter loads its text here. No service
            // command goes back (it is already there), and the save rides
            // the normal load path, so screen-off returns find the spot.
            scope.launch {
                stream.chapterPos.collect { pos ->
                    if (pos != null && pos != _state.value.chapterIndex) {
                        followStreamChapter(pos)
                    }
                }
            }
        }
        scope.launch {
            val saved = try {
                progress.load(bookId).getOrNull()
            } catch (_: Exception) {
                null
            }
            val startChapter = if (chapterCount > 0) {
                (saved?.chapterIndex ?: 0).coerceIn(0, chapterCount - 1)
            } else {
                0
            }
            loadChapter(startChapter, saved?.sentenceSid)
        }
    }

    /** Cancels loads and the settle debounce (screen disposed). */
    fun clear() {
        loadJob?.cancel()
        settleJob?.cancel()
        scope.cancel()
    }

    /**
     * Chapter list jump (chapter list screen). Validates via
     * [coerceChapterJump]; out-of-range is a no-op. Loads the chapter start
     * and saves it on success. ST5: a live stream moves to the chapter too.
     */
    fun jumpToChapter(index: Int) {
        val target = coerceChapterJump(index, chapterCount) ?: return
        if (target == _state.value.chapterIndex && _state.value.chapter != null) return
        settleJob?.cancel()
        live?.seekToChapter(target)
        loadChapter(target, null)
    }

    /**
     * Read-mode chapter stepping (ends are no-ops via [coerceChapterJump]).
     * Loads the chapter start and saves it on success, same as
     * [jumpToChapter]; a live stream moves along too.
     */
    fun nextChapter() {
        jumpToChapter(_state.value.chapterIndex + 1)
    }

    /** Twin of [nextChapter] toward the book start. */
    fun previousChapter() {
        jumpToChapter(_state.value.chapterIndex - 1)
    }

    /**
     * Service-led chapter move (voice crossed the chapter end): loads the
     * text like [jumpToChapter] but sends no command back — commanding the
     * service would restart the chapter it just left. Out-of-range is a
     * no-op via [coerceChapterJump], same as manual jumps.
     */
    private fun followStreamChapter(pos: Int) {
        val target = coerceChapterJump(pos, chapterCount) ?: return
        if (target == _state.value.chapterIndex && _state.value.chapter != null) return
        settleJob?.cancel()
        loadChapter(target, null)
    }

    /** Manual scroll detached the view (same rule as the timed reader). */
    fun onUserScrolled() {
        _state.update { it.copy(follow = reduceFollow(it.follow, FollowEvent.UserScrolled)) }
    }

    /** "Back to now" re-attaches at [UnrenderedReaderState.currentSid]. */
    fun onBackToNow() {
        _state.update { it.copy(follow = reduceFollow(it.follow, FollowEvent.BackToNow)) }
    }

    /**
     * Tap arms the jump prompt while a live voice is attached (mirrors the
     * rendered reader's confirm step: an accidental tap never loses the
     * place). With no live voice there is no audio to lose, so the reading
     * position moves immediately. Unknown sids are ignored.
     */
    fun onSentenceTap(sid: Int) {
        val current = _state.value
        val chapter = current.chapter ?: return
        if (chapter.sentencesInOrder().none { it.sid == sid }) return
        if (current.liveSid != null) {
            _state.update { it.copy(pendingTapSid = sid) }
            return
        }
        moveReadingPosition(sid)
    }

    /** Prompt confirmed: move the reading position and restart the voice there. */
    fun confirmTapJump() {
        val current = _state.value
        val pending = current.pendingTapSid ?: return
        val chapter = current.chapter
        val sentences = chapter?.sentencesInOrder().orEmpty()
        if (sentences.none { it.sid == pending }) {
            _state.update { it.copy(pendingTapSid = null) }
            return
        }
        // Apply only if the chapter was not swapped since the read (the voice
        // can cross a chapter end while the prompt is open); else drop the tap.
        var applied = false
        var alreadySpoken = false
        _state.update {
            applied = it.chapter === chapter
            alreadySpoken = it.liveSid == pending
            if (!applied) it.copy(pendingTapSid = null) else it.copy(
                currentSid = pending,
                pendingTapSid = null,
                // The sid flow never re-emits the spoken sentence, so re-attach now.
                follow = if (alreadySpoken) reduceFollow(it.follow, FollowEvent.TextJump) else it.follow
            )
        }
        if (!applied) return
        val streamIndex = streamIndexOf(sentences, pending)
        if (streamIndex >= 0) {
            // Re-attach only when the voice gets there: the old sentence
            // stays highlighted while the stream restarts.
            if (!alreadySpoken) pendingFollowSid = pending
            live?.restartAt(streamIndex)
        }
        saveReadingPosition(current.chapterIndex, pending)
    }

    /** Prompt dismissed: close it, playback and position untouched. */
    fun dismissTapJump() {
        _state.update { if (it.pendingTapSid != null) it.copy(pendingTapSid = null) else it }
    }

    private fun moveReadingPosition(sid: Int) {
        val current = _state.value
        val chapter = current.chapter ?: return
        // Apply and save only if the chapter was not swapped since the read.
        var applied = false
        _state.update {
            applied = it.chapter === chapter
            if (!applied) it else it.copy(
                currentSid = sid,
                // An explicit tap is a text jump: re-attach like the rendered
                // reader (a manual scroll had detached follow).
                follow = reduceFollow(it.follow, FollowEvent.TextJump)
            )
        }
        if (!applied) return
        val streamIndex = streamIndexOf(chapter.sentencesInOrder(), sid)
        if (streamIndex >= 0) live?.restartAt(streamIndex)
        saveReadingPosition(current.chapterIndex, sid)
    }

    /**
     * Stream index for [sid]: the service drops blank sentences
     * (`PlaybackService.buildStreamChapter`), so the reading index is not
     * the stream index.
     */
    private fun streamIndexOf(sentences: List<Sentence>, sid: Int): Int =
        sentences.filter { it.text.isNotBlank() }.indexOfFirst { it.sid == sid }

    /**
     * The screen reports the top visible sentence on every scroll; when
     * scrolling goes idle (debounced) that sentence becomes the saved
     * reading position. Rapid scrolls keep only the last report; unknown
     * sids settle to nothing.
     */
    fun onTopVisibleSid(sid: Int) {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(debounceMs)
            settleReadingPosition(sid)
        }
    }

    private fun settleReadingPosition(sid: Int) {
        val current = _state.value
        // Following means the position is led by the voice or a tap; a stale scroll report must not win.
        if (current.follow == FollowState.Following) return
        val chapter = current.chapter ?: return
        if (chapter.sentencesInOrder().none { it.sid == sid }) return
        var applied = false
        _state.update {
            applied = it.chapter === chapter
            if (applied && it.currentSid != sid) it.copy(currentSid = sid) else it
        }
        if (applied) saveReadingPosition(current.chapterIndex, sid)
    }

    private fun loadChapter(chapterIndex: Int, restoreSid: Int?) {
        loadJob?.cancel()
        pendingFollowSid = null
        _state.update { it.copy(
            chapterIndex = chapterIndex,
            chapter = null,
            follow = reduceFollow(it.follow, FollowEvent.ChapterChanged),
            currentSid = null,
            pendingTapSid = null,
            isTextLoading = true,
            textError = null,
            textKind = null
        ) }
        loadJob = scope.launch {
            val path = textPathForChapter(chapterIndex)
            val result = if (path == null) {
                Result.failure(
                    ChapterTextUnavailable("chapter ${chapterIndex + 1}: no text listed in manifest")
                )
            } else {
                ChapterTextLoader.load(storage, path)
            }
            result.fold(
                onSuccess = { chapter ->
                    val sentences = chapter.sentencesInOrder()
                    val sid = restoreReadingSid(restoreSid, sentences)
                    _state.update { it.copy(
                        chapterIndex = chapterIndex,
                        chapter = chapter,
                        // A live sid that arrived during the load wins (the flow
                        // never re-emits it) when it belongs to this chapter.
                        currentSid = it.liveSid?.takeIf { live -> sentences.any { s -> s.sid == live } } ?: sid,
                        isTextLoading = false,
                        textError = null,
                        textKind = null,
                        follow = FollowState.Following
                    ) }
                    if (sid != null) saveReadingPosition(chapterIndex, sid)
                },
                onFailure = { error ->
                    val kind = when (error) {
                        is ChapterTextPdfForm -> TextKind.PdfForm
                        is ChapterTextUnavailable ->
                            if (isImporting()) TextKind.Preparing else TextKind.Missing
                        else -> TextKind.Corrupt
                    }
                    _state.update { it.copy(
                        chapterIndex = chapterIndex,
                        chapter = null,
                        currentSid = null,
                        isTextLoading = false,
                        textError = error.message ?: "text unavailable",
                        textKind = kind
                    ) }
                }
            )
        }
    }

    private fun saveReadingPosition(chapterIndex: Int, sid: Int) {
        scope.launch {
            try {
                progress.save(bookId, chapterIndex, 0L, sentenceSid = sid)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        /** Scroll-idle delay before the top sentence becomes the position. */
        const val READ_SETTLE_MS = 750L
    }
}
