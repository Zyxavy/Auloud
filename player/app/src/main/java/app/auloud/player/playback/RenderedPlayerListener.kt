package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player

/**
 * The rendered player's listener, moved out of [PlaybackService] unchanged:
 * progress save triggers (chapter change, seek, pause, end) and the CP4
 * corrupt-chapter policy.
 *
 * CP4: [consecutiveErrors] counts back-to-back onPlayerError with no
 * intervening STATE_READY (see [PlaybackErrorPolicy]). Reset on READY and
 * after a storage-loss pause so the next user Play retries naturally.
 */
internal class RenderedPlayerListener(
    private val currentPlayer: () -> Player?,
    private val recorder: ProgressRecorder,
    private val advanceChapter: (direction: Int) -> Boolean,
) : Player.Listener {

    private var consecutiveErrors = 0

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            recorder.saveNow("chapter-change")
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            // RA7: a seek (tap-to-jump, slider, Read-mode settle) persists
            // immediately - a paused seek has no other save trigger.
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                recorder.saveNow("seek")
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val player = currentPlayer() ?: return
            // Pause (not end-of-playlist): persist the spot immediately.
            if (!isPlaying && player.playbackState != Player.STATE_ENDED) {
                recorder.saveNow("pause")
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // ST4: a finished rendered chapter advances first (a streaming
            // next chapter takes over); only a true book end saves finished.
            if (playbackState == Player.STATE_ENDED && !advanceChapter(1)) {
                recorder.saveFinishedNow()
            }
            // CP4: a chapter that reaches READY actually loads, so the
            // back-to-back error streak is over.
            if (playbackState == Player.STATE_READY) consecutiveErrors = 0
        }

        override fun onPlayerError(error: PlaybackException) {
            val player = currentPlayer() ?: return
            val index = player.currentMediaItemIndex
            val label = player.currentMediaItem?.mediaMetadata?.title?.toString()
                ?.takeIf { it.isNotBlank() } ?: "chapter ${index + 1}"
            when (PlaybackErrorPolicy.decide(error.errorCode, consecutiveErrors)) {
                PlayerErrorDecision.StorageLoss -> {
                    consecutiveErrors = 0
                    Log.w(TAG, "storage unavailable (${error.errorCodeName}); pausing")
                    SkipNoticeMonitor.notifyStorageUnavailable()
                    try {
                        player.pause()
                    } catch (e: Exception) {
                        Log.w(TAG, "storage pause: ${e.message}")
                    }
                }
                PlayerErrorDecision.Skip -> {
                    consecutiveErrors += 1
                    Log.w(TAG, "chapter $index unreadable (${error.errorCodeName}); skipping")
                    SkipNoticeMonitor.notifySkipped(label)
                    if (player.hasNextMediaItem()) {
                        player.seekToNextMediaItem()
                        player.prepare()
                    } else {
                        player.stop()
                    }
                }
            }
        }

    private companion object {
        private const val TAG = "AuloudPlayback"
    }
}
