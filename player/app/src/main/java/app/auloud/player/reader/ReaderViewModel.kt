package app.auloud.player.reader

import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.ChapterTextPdfForm
import app.auloud.player.bundle.ChapterTextUnavailable
import app.auloud.player.playback.PlaybackState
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * RA3: turns playback state + chapter text into [ReaderState].
 *
 * Inputs are constructor-injected so tests drive a fake playback flow and
 * fake storage (no Media3, no Android): [playback] is the controller's
 * state, [textPathForChapter] resolves a 0-based chapter index to its
 * `text/chNNN.json` path (null when the manifest lists none), and
 * [onSeekTo] performs the audio seek (wired to the controller in RA7;
 * read-only position setting also lands there).
 *
 * Behavior:
 *
 * - Chapter change (auto-advance, next/previous) loads the new chapter's
 *   text, drops the old one immediately, and resets follow to [Following]
 *   at the chapter start.
 * - A ~200 ms ticker ([tickerMs]) recomputes the highlight while playing.
 *   The tick path allocates nothing and copies state only when [currentSid]
 *   actually changes; [positionMs] comes from playback emissions, never the
 *   tick, so idle ticks emit nothing downstream.
 * - Text load failure keeps the controls usable: chapter null, [currentSid]
 *   null, [textError] set (RA10 renders it).
 *
 * The ViewModel owns its coroutines (a [SupervisorJob] over [dispatcher]);
 * call [clear] when the screen is disposed, like `ViewModel.onCleared`.
 * Tests pass an unconfined dispatcher and [clear] at the end so the ticker
 * cannot outlive the test.
 *
 * API 24 safe: coroutines + kotlinx.serialization only.
 */
class ReaderViewModel(
    private val playback: StateFlow<PlaybackState>,
    private val storage: BundleStorage,
    private val textPathForChapter: (Int) -> String?,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val tickerMs: Long = READER_TICK_MS,
    private val onSeekTo: (Long) -> Unit = {},
    private val onPlay: () -> Unit = {},
    debounceMs: Long = READ_SETTLE_MS
) {

    private val _state = MutableStateFlow(ReaderState())
    val state: StateFlow<ReaderState> = _state

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var index: SentenceIndex? = null
    private var loadStartedFor: Int? = null
    private var loadJob: Job? = null
    private val readingPosition = ReadingPositionDebounce(
        scope, debounceMs, { _state.value.chapter }, ::settleReadingPosition
    )
    private val lagTracker = LagTracker()

    init {
        scope.launch { playback.collect { onPlayback(it) } }
        scope.launch {
            while (isActive) {
                delay(tickerMs)
                onTick()
            }
        }
    }

    /** Cancels the collectors and the ticker (screen disposed). */
    fun clear() {
        loadJob?.cancel()
        scope.cancel()
    }

    /** Manual scroll detached the view (RA5 scrolls; this only flips state). */
    fun onUserScrolled() {
        _state.value = _state.value.let { it.copy(follow = reduceFollow(it.follow, FollowEvent.UserScrolled)) }
    }

    /** "Back to now" re-attaches (RA5 performs the scroll to [currentSid]). */
    fun onBackToNow() {
        _state.value = _state.value.let { it.copy(follow = reduceFollow(it.follow, FollowEvent.BackToNow)) }
    }

    /**
     * Tap-to-jump (RA6, confirm step added as a CP3 follow-up): arm the
     * confirm prompt instead of seeking. Unknown sids are ignored. The seek
     * itself happens in [confirmTapJump]; [dismissTapJump] closes the prompt.
     */
    fun onSentenceTap(sid: Int) {
        index?.startMsOf(sid) ?: return
        _state.value = _state.value.copy(pendingTapSid = sid)
    }

    /** Prompt confirmed: seek to the tapped sentence and re-attach. */
    fun confirmTapJump() {
        val pending = _state.value.pendingTapSid ?: return
        val startMs = index?.startMsOf(pending) ?: run {
            _state.value = _state.value.copy(pendingTapSid = null)
            return
        }
        // Clear the prompt before seeking: the seek emits a playback snapshot at once,
        // and the collector must not copy the state with the prompt still armed.
        _state.update {
            it.copy(
                pendingTapSid = null,
                follow = reduceFollow(it.follow, FollowEvent.TextJump)
            )
        }
        onSeekTo(startMs)
        onPlay()
    }

    /** Prompt dismissed: close it, playback untouched. */
    fun dismissTapJump() {
        if (_state.value.pendingTapSid != null) {
            _state.value = _state.value.copy(pendingTapSid = null)
        }
    }

    /**
     * Read-mode position (RA7): the screen reports the top visible sentence
     * on every scroll; when scrolling goes idle (debounced) that sentence
     * becomes the saved position via a paused seek (the service's usual
     * save follows the seek). Ignored outside Read mode, where the audio
     * owns the position, and while Following (a tap or the audio leads; only
     * a detached user scroll settles). Rapid scrolls keep only the last report.
     */
    fun onTopVisibleSid(sid: Int) {
        if (_state.value.mode != ReaderMode.Read) return
        readingPosition.report(sid)
    }

    private fun settleReadingPosition(sid: Int) {
        val current = _state.value
        if (current.mode != ReaderMode.Read || current.chapter == null) return
        // Following means a tap or the audio leads; a stale scroll report must not seek over it.
        if (current.follow == FollowState.Following) return
        val startMs = index?.startMsOf(sid) ?: return
        onSeekTo(startMs)
        val updated = _state.value
        if (updated.currentSid != sid) _state.value = updated.copy(currentSid = sid)
    }

    /** Mode switch never loses the place: chapter/sid/position are untouched. */
    fun setMode(mode: ReaderMode) {
        val current = _state.value
        if (current.mode != mode) _state.value = current.copy(mode = mode)
    }

    private fun onPlayback(snapshot: PlaybackState) {
        if (snapshot.chapterIndex != loadStartedFor) {
            startLoad(snapshot.chapterIndex, snapshot.positionMs)
        }
        val chapterIndex = index
        val indexed = chapterIndex != null && snapshot.chapterIndex == loadStartedFor
        // Atomic: this runs on the collector thread while the UI thread edits the state.
        _state.update { current ->
            val sid = if (indexed) chapterIndex!!.currentSid(snapshot.positionMs) else current.currentSid
            val base = current.copy(
                positionMs = snapshot.positionMs,
                isPlaying = snapshot.isPlaying
            )
            applySid(base, sid, snapshot.positionMs)
        }
    }

    /**
     * RA9: single point where the highlight moves (ticker + playback
     * paths). Records the lag sample and carries the running
     * average/maximum; unchanged sids return the state untouched so the
     * flow stays silent between sentence changes.
     */
    private fun applySid(state: ReaderState, sid: Int?, positionMs: Long): ReaderState {
        if (sid == state.currentSid) return state
        if (sid != null) {
            index?.startMsOf(sid)?.let { startMs ->
                lagTracker.record(positionMs - startMs)
            }
        }
        return state.copy(
            currentSid = sid,
            lagAvgMs = lagTracker.averageMs,
            lagMaxMs = lagTracker.maxMs
        )
    }

    /**
     * Hot path (~200 ms while playing): one binary search, no allocation
     * beyond the boxed result, and a state copy only when the highlight
     * actually moves.
     */
    private fun onTick() {
        val chapterIndex = index ?: return
        val position = playback.value.positionMs
        _state.update { current ->
            if (!current.isPlaying || current.chapter == null) current
            else applySid(current, chapterIndex.currentSid(position), position)
        }
    }

    /**
     * RA7: the manifest (hence text paths) arrives after the first load
     * attempt, which fails as "no text listed". Retry the current chapter
     * once paths may exist; a loaded chapter makes this a no-op.
     */
    fun retryCurrentChapter() {
        if (_state.value.chapter != null) return
        val chapterIndex = _state.value.chapterIndex
        loadStartedFor = null
        startLoad(chapterIndex, playback.value.positionMs)
    }
    private fun startLoad(chapterIndex: Int, positionMs: Long) {
        readingPosition.cancel()
        loadStartedFor = chapterIndex
        loadJob?.cancel()
        index = null
        lagTracker.reset()
        _state.value = _state.value.copy(
            chapterIndex = chapterIndex,
            chapter = null,
            follow = reduceFollow(_state.value.follow, FollowEvent.ChapterChanged),
            currentSid = null,
            positionMs = positionMs,
            isTextLoading = true,
            textError = null,
            textKind = null,
            legacyPdfPages = emptyList(),
            pendingTapSid = null,
            lagAvgMs = null,
            lagMaxMs = null
        )
        loadJob = scope.launch {
            val path = textPathForChapter(chapterIndex)
            val result = if (path == null) {
                Result.failure(
                    ChapterTextUnavailable("chapter ${chapterIndex + 1}: no text listed in manifest")
                )
            } else {
                ChapterTextLoader.load(storage, path)
            }
            // A newer chapter load started while this one ran: stale, drop it.
            if (loadStartedFor != chapterIndex) return@launch
            result.fold(
                onSuccess = { chapter ->
                    val built = SentenceIndex(chapter.blocks)
                    // Only adopt when still current (a chapter change may have
                    // landed between the guard above and this line).
                    if (loadStartedFor != chapterIndex) return@launch
                    index = built
                    val position = playback.value.positionMs
                    _state.value = _state.value.copy(
                        chapter = chapter,
                        currentSid = built.currentSid(position),
                        positionMs = position,
                        isTextLoading = false,
                        textError = null,
                        textKind = null,
                        lagAvgMs = null,
                        lagMaxMs = null
                    )
                },
                onFailure = { error ->
                    if (loadStartedFor != chapterIndex) return@launch
                    index = null
                    _state.value = _state.value.copy(
                        chapter = null,
                        currentSid = null,
                        isTextLoading = false,
                        textError = error.message ?: "text unavailable",
                        legacyPdfPages = (error as? ChapterTextPdfForm)?.pages.orEmpty(),
                        textKind = when (error) {
                            is ChapterTextPdfForm -> TextKind.PdfForm
                            is ChapterTextUnavailable -> TextKind.Missing
                            else -> TextKind.Corrupt
                        }
                    )
                }
            )
        }
    }

    companion object {
        const val READER_TICK_MS = 200L

        /** Scroll-idle delay before the top sentence becomes the position. */
        const val READ_SETTLE_MS = 750L
    }
}
