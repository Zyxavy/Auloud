package app.auloud.player.playback

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import app.auloud.player.BuildConfig
import app.auloud.player.reader.coerceChapterJump
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.settings.debugLog
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * WP7: `MediaController` wrapper bound to the WP6 [PlaybackService].
 *
 * Exposes [state] (`isPlaying`, `chapterIndex`, `chapterTitle`, `positionMs`,
 * `durationMs`, plus book title/count/connection for the UI). Progress saving
 * stays entirely in the service; this controller never writes progress.
 *
 * Scope ownership: the caller owns [scope] (e.g. `rememberCoroutineScope`);
 * the controller only holds the ticker [Job], cancelled in [release]. Call
 * [connect] once the service has been started with
 * [PlaybackIntents.EXTRA_BOOK_ID] (the Player screen does that; the service
 * then loads the book paused at its saved spot), and [release] when the
 * screen is disposed (`DisposableEffect`) or cleared. Leaving the screen
 * releases the controller but the service session (playlist + position)
 * survives, so returning reconnects to the same spot.
 *
 * Position ticker: ~500 ms (150 ms while a claimed stream is playing),
 * main-safe reads of the controller. [PlayerStateHolder]
 * suppresses emissions when nothing changed, so idle ticks allocate nothing
 * and recompose nothing on the slow Tab E.
 *
 * Stale-callback safety: `buildAsync()` resolves asynchronously, so [connect]
 * captures a [ConnectGuard] token and the listener re-checks it before and
 * after `get()`; [release] invalidates pending tokens, making a
 * late-resolving connect a no-op (no resurrected controller, no ticker).
 *
 * API 24 safe: no `java.time`, no `java.io.File`, no `Context.mainExecutor`
 * (API 28); callbacks run on the Guava direct executor (the caller connects
 * from the main thread).
 */
class PlaybackController(
    private val appContext: Context,
    private val scope: CoroutineScope
) {

    private val holder = PlayerStateHolder()
    val state: StateFlow<PlaybackState> = holder.state

    private val connectGuard = ConnectGuard()
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var ticker: Job? = null

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            refresh("isPlaying")
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            refresh("transition")
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            refresh("playbackState")
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            refresh("timeline")
        }
    }

    /** Connects to the service session. Idempotent; safe to call once per screen. */
    fun connect() {
        if (controllerFuture != null) return
        val token = connectGuard.beginConnect()
        val connectStart = SystemClock.elapsedRealtime()
        debugLog(TAG) { "connect start t=$connectStart" }
        val appToken = SessionToken(appContext, PlaybackIntents.serviceComponent(appContext))
        val future = MediaController.Builder(appContext, appToken).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                // Stale (release ran first): no-op. release() already covered
                // this future, so neither assign the controller nor touch the
                // holder nor start the ticker.
                if (!connectGuard.shouldResolve(token)) return@addListener
                val resolved = try {
                    future.get()
                } catch (e: Exception) {
                    Log.w(TAG, "connect failed: ${e.message}")
                    null
                }
                // Re-check after get(): release may have landed while resolving.
                if (!connectGuard.shouldResolve(token)) return@addListener
                if (resolved == null) {
                    holder.onDisconnected()
                    return@addListener
                }
                debugLog(TAG) { "connected in ${SystemClock.elapsedRealtime() - connectStart}ms" }
                controller = resolved
                resolved.addListener(listener)
                syncSpeed()
                refresh("connect")
                startTicker()
            },
            MoreExecutors.directExecutor()
        )
    }

    /** Cancels the ticker, detaches the listener and releases the controller future. */
    fun release() {
        // Invalidate first so a late-resolving connect listener is a no-op.
        connectGuard.release()
        ticker?.cancel()
        ticker = null
        val resolved = controller
        if (resolved != null) {
            try {
                resolved.removeListener(listener)
            } catch (e: Exception) {
                Log.w(TAG, "release removeListener: ${e.message}")
            }
        }
        controller = null
        controllerFuture?.let { future ->
            try {
                MediaController.releaseFuture(future)
            } catch (e: Exception) {
                Log.w(TAG, "release future: ${e.message}")
            }
        }
        controllerFuture = null
        holder.onDisconnected()
    }

    fun play() {
        controller?.play()
    }

    fun pause() {
        controller?.pause()
    }

    fun togglePlayPause() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    /**
     * Seeks within the current chapter, clamped via [clampSeekRequest].
     *
     * Pushes one immediate refresh: the ticker only fires while playing, so
     * without this a paused seek would display stale position until the next
     * play. Single allocation-light update; the holder suppresses no-ops.
     */
    fun seekTo(positionMs: Long) {
        val c = controller ?: return
        c.seekTo(clampSeekRequest(positionMs, chapterDurationOf(c)))
        refresh("seek")
    }

    /**
     * ST5: sentence-index seek for live streams. Stream positions are
     * sentence indexes with an unset duration (which [clampSeekRequest]
     * would clamp to 0), so an unset duration seeks raw; a known duration
     * takes the normal clamped path (same call, same refresh).
     */
    fun seekToSentence(index: Int) {
        val c = controller ?: return
        if (c.duration == C.TIME_UNSET) {
            c.seekTo(index.coerceAtLeast(0).toLong())
        } else {
            c.seekTo(clampSeekRequest(index.toLong(), chapterDurationOf(c)))
        }
        refresh("seekSentence")
    }

    fun stepLiveSentence(bookId: String, chapterIndex: Int, direction: Int) {
        val c = controller ?: return
        val args = Bundle().apply {
            putString("bookId", bookId)
            putInt("chapterIndex", chapterIndex)
            putInt("direction", direction)
        }
        c.sendCustomCommand(SessionCommand(STEP_LIVE_SENTENCE, Bundle.EMPTY), args).addListener(
            { refresh("stepLiveSentence") },
            MoreExecutors.directExecutor()
        )
    }

    /**
     * ST5: chapter step for single-item timelines. The stream player
     * routes these through its navigator (chapter switch); on rendered
     * multi-item playlists they behave exactly like the guarded versions
     * (ends are no-ops either way).
     */
    fun streamNextChapter() {
        controller?.seekToNextMediaItem()
        refresh("streamNext")
    }

    /** ST5: previous-chapter twin of [streamNextChapter]. */
    fun streamPreviousChapter() {
        controller?.seekToPreviousMediaItem()
        refresh("streamPrev")
    }

    fun nextChapter() {
        val c = controller ?: return
        if (c.hasNextMediaItem()) c.seekToNextMediaItem()
    }

    /**
     * CP3: jump to a chapter by index (chapter list screen).
     *
     * Validates via [coerceChapterJump]; out-of-range is a no-op. Seeks to
     * the chapter start and refreshes immediately (same paused-seek reason
     * as [seekTo]: the ticker only fires while playing).
     */
    fun seekToChapter(index: Int) {
        val c = controller ?: return
        val target = coerceChapterJump(index, c.mediaItemCount) ?: return
        c.seekTo(target, 0L)
        refresh("chapterJump")
    }

    /**
     * RA8: playback speed (0.75x-2.0x, pitch preserved). Clamped, applied
     * to the player when connected, and persisted globally; [connect]
     * re-applies the saved speed because a fresh player starts at 1x.
     */
    fun setSpeed(speed: Float) {
        val clamped = clampSpeed(speed)
        PrefsReaderModeStore.fromContext(appContext).setPlaybackSpeed(clamped)
        try {
            controller?.setPlaybackParameters(
                PlaybackParameters(clamped, 1.0f)
            )
        } catch (e: Exception) {
            Log.w(TAG, "setSpeed apply: ${e.message}")
        }
    }

    private fun syncSpeed() {
        val saved = PrefsReaderModeStore.fromContext(appContext).playbackSpeed()
        try {
            controller?.setPlaybackParameters(PlaybackParameters(saved, 1.0f))
        } catch (e: Exception) {
            Log.w(TAG, "syncSpeed: ${e.message}")
        }
    }

    /**
     * RA7 (D-028): Play on a finished book restarts from chapter 1 instead
     * of resuming the end. The seek persists via the service's seek save;
     * playback starts immediately.
     */
    fun restartBook() {
        val c = controller ?: return
        if (c.mediaItemCount <= 0) return
        c.seekTo(0, 0L)
        c.play()
    }

    /**
     * RA7: the single Play/Pause entry for every screen. Finished books
     * restart ([restartBook]); otherwise this toggles like before.
     */
    fun playOrRestart() {
        if (isFinishedBook(state.value)) {
            restartBook()
        } else {
            togglePlayPause()
        }
    }

    fun previousChapter() {
        val c = controller ?: return
        if (c.hasPreviousMediaItem()) c.seekToPreviousMediaItem()
    }

    internal var trackRecordedWords = false

    private fun startTicker() {
        if (ticker != null) return
        // Caller-owned scope; only this Job is cancelled in release().
        ticker = scope.launch {
            while (isActive) {
                // The stream sid rides this poll: 500 ms lagged the highlight
                // and dropped sentences shorter than one tick.
                val streamTick = StreamSidMonitor.bookId != null && controller?.isPlaying == true
                delay(when {
                    streamTick -> STREAM_TICKER_MS
                    trackRecordedWords && controller?.isPlaying == true -> 60L
                    else -> TICKER_MS
                })
                val c = controller ?: continue
                // Cheap read; holder drops the update when nothing changed,
                // so a paused screen costs no allocations/recompositions.
                // An active sleep timer keeps ticking while paused so the
                // remaining display stays live (one volatile read). A
                // pending skip/storage notice does the same so a paused
                // error still reaches the UI. A claimed stream with no sid
                // yet keeps ticking so the preparing state appears before
                // the TTS build finishes.
                val preparing = StreamSidMonitor.bookId != null &&
                    StreamSidMonitor.sid == null
                if (c.isPlaying || SleepTimerMonitor.active ||
                    SkipNoticeMonitor.hasPending || preparing
                ) {
                    refresh("tick")
                }
            }
        }
    }

    private fun refresh(reason: String) {
        val c = controller ?: return
        // CP4: take the pending skip/storage notice, if any. Each skip
        // surfaces exactly once (consume clears the slot); the holder
        // retains it until the UI dismisses it via clearSkipNotice().
        val freshNotice = SkipNoticeMonitor.consume()
        holder.onSnapshot(
            ControllerSnapshot(
                isPlaying = c.isPlaying,
                chapterIndex = c.currentMediaItemIndex,
                chapterTitle = c.currentMediaItem?.mediaMetadata?.title?.toString(),
                bookTitle = c.currentMediaItem?.mediaMetadata?.artist?.toString(),
                positionMs = c.currentPosition.coerceAtLeast(0L),
                durationMs = chapterDurationOf(c),
                chapterCount = c.mediaItemCount.coerceAtLeast(0),
                isConnected = true,
                // RA8: sleep countdown copied from the service snapshot.
                sleepRemainingMs = SleepTimerMonitor.remainingMs,
                // ST5: live voice sid copied from the service snapshot.
                streamSid = StreamSidMonitor.sid,
                // Reader follows the voice across chapter ends.
                streamChapterPos = StreamSidMonitor.chapterPos.takeIf { it >= 0 },
                // A different book's reader must never adopt this stream.
                streamBookId = StreamSidMonitor.bookId,
                // WP9: the overlay's save time comes from the service's
                // saver, never the UI clock. Gated so release behavior is
                // unchanged (stays 0, overlay absent); a volatile read,
                // no allocation on the ticker path.
                lastSaveWallMs = if (BuildConfig.DEBUG) DebugSaveTracker.lastSaveWallMs else 0L,
                skipNotice = freshNotice
            )
        )
    }

    /**
     * CP4: UI dismissal for the transient skip/storage notice (tap or
     * ~6 s timeout). Clears the holder field so rotation cannot
     * resurrect it; the monitor slot is already consumed.
     */
    fun clearSkipNotice() {
        holder.clearSkipNotice()
    }

    private fun chapterDurationOf(c: MediaController): Long {
        val d = c.duration
        return if (d == C.TIME_UNSET) 0L else d.coerceAtLeast(0L)
    }

    companion object {
        private const val TICKER_MS = 500L
        private const val STREAM_TICKER_MS = 150L
        private const val TAG = "AuloudPlayer"
    }
}
