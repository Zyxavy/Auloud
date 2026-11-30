package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.util.UnstableApi
import app.auloud.player.data.ProgressRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Progress writes for [PlaybackService], moved out of it unchanged.
 *
 * WP9: the single choke point for ALL save initiations (periodic, pause,
 * chapter-change, task-removed, destroy, end-of-book), so every save
 * point logs in one consistent format under [SAVE_TAG] and records the
 * wall-clock time for the debug overlay via [onSaveStarted].
 *
 * FP2: back-to-back write failures with no intervening success are
 * counted; at the [ProgressSavePolicy] threshold [publishNotice] gets
 * [PlaybackService.SAVE_FAILED_MESSAGE] and the streak resets, so a stuck
 * store re-notifies instead of spamming.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ProgressSaver(
    private val scope: CoroutineScope,
    private val repository: ProgressRepository,
    private val uptimeMs: () -> Long,
    private val publishNotice: (String) -> Unit,
    private val onSaveStarted: () -> Unit,
) {
    /** Uptime of the last successful write (or [markSaved]); drives the periodic throttle. */
    var lastSaveUptimeMs: Long = 0L
        private set

    private var consecutiveSaveFailures = 0

    /** Restart the periodic throttle window without writing. */
    fun markSaved() {
        lastSaveUptimeMs = uptimeMs()
    }

    /**
     * Writes [point] in the service scope. [context] defaults to inheriting
     * scope cancellation; callers that must survive teardown (onDestroy)
     * pass [kotlinx.coroutines.NonCancellable].
     */
    fun launch(
        point: ProgressSavePolicy.SavePoint,
        reason: String,
        context: CoroutineContext = EmptyCoroutineContext,
        finished: Boolean = false,
        sentenceSid: Int? = null
    ): Job {
        onSaveStarted()
        return scope.launch(context) {
            val result = repository.save(point.bookId, point.chapterIndex, point.positionMs, sentenceSid)
            if (result.isSuccess) {
                // FP2: the throttle advances only on write success, so a
                // failed save stays armed and the next tick retries it.
                lastSaveUptimeMs = uptimeMs()
                consecutiveSaveFailures = 0
                Log.i(
                    SAVE_TAG,
                    "progress saved reason=$reason book=${point.bookId} " +
                        "chapter=${point.chapterIndex} pos=${point.positionMs}" +
                        (if (sentenceSid != null) " sid=$sentenceSid" else "") +
                        if (finished) " finished" else ""
                )
            } else {
                Log.w(SAVE_TAG, "progress save failed reason=$reason: ${result.exceptionOrNull()?.message}")
                consecutiveSaveFailures += 1
                if (ProgressSavePolicy.shouldNotifySaveFailure(consecutiveSaveFailures)) {
                    consecutiveSaveFailures = 0
                    publishNotice(PlaybackService.SAVE_FAILED_MESSAGE)
                }
            }
        }
    }

    companion object {
        /**
         * WP9: progress-save log tag (log-tag convention: `Auloud*`, <= 23
         * chars). Lifecycle (create/destroy/task-removed/load) stays on
         * the service tag so service kills filter separately from save cadence.
         * Filter both with:
         * `adb logcat -s AuloudPlayback:V AuloudProgress:V`
         */
        const val SAVE_TAG = "AuloudProgress"
    }
}
