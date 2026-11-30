package app.auloud.player.playback

import android.util.Log
import androidx.media3.common.Player
import app.auloud.player.render.ChapterMediaMap
import app.auloud.player.render.END_OF_RENDERED_MESSAGE
import app.auloud.player.render.RenderServicePolicy
import app.auloud.player.render.isEndOfRenderedPortion

/**
 * Decides WHAT to save for [PlaybackService] (the save points themselves go
 * through [ProgressSaver]), moved out of it unchanged. Every input is read
 * at call time through a lambda, so the values are exactly the service's
 * live state: the loaded book (never one whose load is in flight), the
 * media-to-chapter map and the durations.
 *
 * [saveStream] saves the stream's sentence spot when the stream is the
 * attached player and returns true when it owned the save.
 */
internal class ProgressRecorder(
    private val saver: ProgressSaver,
    private val currentPlayer: () -> Player?,
    private val saveStream: (Player, String) -> Boolean,
    private val loadedBookId: () -> String?,
    private val currentMap: () -> ChapterMediaMap?,
    private val chapterDurations: () -> List<Long>,
    private val advanceChapter: (direction: Int) -> Boolean,
) {
    /** Persists the current spot; skipped when nothing playable is loaded. */
    fun saveNow(reason: String) {
        val player = currentPlayer() ?: return
        // ST4: the stream path saves its sentence sid, never milliseconds.
        if (saveStream(player, reason)) return
        // RN8 (media-to-chapter save conversion): the playlist index is a
        // media index, but the store is keyed by manifest chapter position.
        // Unmapped indexes save nothing instead of the wrong chapter.
        val chapterPos = RenderServicePolicy.chapterPosForMedia(
            player.currentMediaItemIndex,
            currentMap()
        ) ?: run {
            Log.w(TAG, "save skipped: media ${player.currentMediaItemIndex} has no chapter")
            return
        }
        // Rendered saves key on the LOADED book (the one whose media the
        // player holds), never currentBookId: a load-in-progress changes
        // currentBookId before the new media is attached, and saving the old
        // position under the new id is the bug this guards.
        val bookId = loadedBookId() ?: return
        val point = ProgressSavePolicy.pointOrNull(
            bookId,
            chapterPos,
            player.currentPosition.coerceAtLeast(0L)
        ) ?: return
        saver.launch(point, reason)
    }

    /** At the end of the final chapter: mark finished (last chapter, full duration). */
    fun saveFinishedNow() {
        val player = currentPlayer() ?: return
        // The loaded book, never a book whose load is still in flight.
        val bookId = loadedBookId() ?: return
        // RN8 (end-of-portion message): a partial book stopping at the end
        // of its rendered portion is not finished, so it surfaces the stop
        // message through the notice channel and never writes a finished
        // save. Fully rendered books behave exactly as before.
        val map = currentMap()
        if (!RenderServicePolicy.finishedSaveAllowed(map)) {
            if (map != null && isEndOfRenderedPortion(player.currentMediaItemIndex, map)) {
                // ST4: the rendered portion ends but the book goes on
                // streaming: switch instead of stopping with a message.
                if (advanceChapter(1)) return
                Log.i(TAG, "end of rendered portion: message surfaced")
                SkipNoticeMonitor.publish(END_OF_RENDERED_MESSAGE)
            }
            return
        }
        val count = player.mediaItemCount
        if (!ProgressSavePolicy.isEndOfBook(player.currentMediaItemIndex, count, playbackEnded = true)) {
            return
        }
        val point = ProgressSavePolicy.finishedPoint(
            bookId, count, chapterDurations().lastOrNull() ?: 0L
        )
        saver.launch(point, "end-of-book", finished = true)
    }

    private companion object {
        private const val TAG = "AuloudPlayback"
    }
}
