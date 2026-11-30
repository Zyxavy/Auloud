package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Where the attached stream is: manifest chapter position and sentence count. */
internal data class StreamPosition(val chapterPos: Int, val chapterSize: Int)

/**
 * RA8: the service-owned sleep countdown, moved out of [PlaybackService]
 * unchanged. [streamPosition] is non-null only for the stream player
 * attached to the session.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SleepController(
    private val scope: CoroutineScope,
    private val currentPlayer: () -> Player?,
    private val streamPosition: (Player) -> StreamPosition?,
    private val chapterDuration: (chapter: Int) -> Long,
    private val saveNow: (reason: String) -> Unit,
    private val uptimeMs: () -> Long,
    private val sleepTimer: SleepTimer = SleepTimer(),
) {
    private var sleepJob: Job? = null

    /**
     * RA8: sleep timer command from the UI ([PlaybackIntents.EXTRA_SLEEP_OPTION], a
     * [SleepOption] name). Runs a 1 s countdown job: fades the volume over
     * the last seconds, then pauses and saves. Cancelling restores full
     * volume. Survives UI closes (service-owned); the remaining time is
     * published via [SleepTimerMonitor] for the controller to copy.
     */
    fun applySleepOption(name: String) {
        val option = try {
            SleepOption.valueOf(name)
        } catch (_: Exception) {
            Log.w(TAG, "sleep timer: unknown option $name")
            return
        }
        sleepJob?.cancel()
        sleepJob = null
        val player = currentPlayer()
        player?.volume = 1f
        if (option == SleepOption.Off || player == null) {
            sleepTimer.cancel()
            SleepTimerMonitor.publish(active = false, remainingMs = null)
            Log.i(TAG, "sleep timer: off")
            return
        }
        // FP1: refuse End-of-chapter on streams (sentence index is not ms).
        if (isStreamEndOfChapterRefused(option, streamPosition(player) != null)) {
            sleepTimer.cancel()
            SleepTimerMonitor.publish(active = false, remainingMs = null)
            SkipNoticeMonitor.publish(PlaybackService.SLEEP_END_OF_CHAPTER_ON_STREAM)
            Log.i(TAG, "sleep timer: end of chapter refused on stream")
            return
        }
        sleepTimer.start(option, uptimeMs())
        Log.i(TAG, "sleep timer: $name")
        sleepJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val current = currentPlayer() ?: break
                val streamAt = streamPosition(current)
                // FP1: a timer set on rendered audio that moves onto a
                // stream refuses instead of fading on sentence counts.
                if (isStreamEndOfChapterRefused(sleepTimer.option, streamAt != null)) {
                    current.volume = 1f
                    sleepTimer.cancel()
                    SleepTimerMonitor.publish(active = false, remainingMs = null)
                    SkipNoticeMonitor.publish(PlaybackService.SLEEP_END_OF_CHAPTER_ON_STREAM)
                    Log.i(TAG, "sleep timer: end of chapter refused on stream")
                    break
                }
                // ST4: streamed chapters count sentences, not milliseconds;
                // position is the sentence index by the same convention.
                // Minute options ignore both (wall-clock deadlines); only
                // End-of-chapter reads them, and streams never reach it.
                val chapter = streamAt?.chapterPos
                    ?: current.currentMediaItemIndex
                val duration = streamAt?.chapterSize?.toLong()
                    ?: chapterDuration(chapter)
                val position = current.currentPosition.coerceAtLeast(0L)
                val now = uptimeMs()
                if (sleepTimer.isExpired(now, position, duration)) {
                    current.volume = 1f
                    try {
                        current.pause()
                    } catch (e: Exception) {
                        Log.w(TAG, "sleep timer pause: ${e.message}")
                    }
                    saveNow("sleep-timer")
                    sleepTimer.cancel()
                    SleepTimerMonitor.publish(active = false, remainingMs = null)
                    Log.i(TAG, "sleep timer: expired, paused")
                    break
                }
                current.volume = sleepTimer.fadeVolume(now, position, duration)
                SleepTimerMonitor.publish(
                    active = true,
                    remainingMs = sleepTimer.remainingMs(now, position, duration)
                )
            }
            sleepJob = null
        }
    }

    private companion object {
        private const val TAG = "AuloudPlayback"
    }
}
