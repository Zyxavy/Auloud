package app.auloud.player.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player

/** Main-thread ownership of the reusable Exo playlist, including pauses between live chapters. */
internal class RenderedPlaylist(private val player: Player) : Player.Listener {
    private var bookId: String? = null
    private var pendingRenderedItems: List<MediaItem> = emptyList()
    private var saveEnabled = false

    fun clear() {
        bookId = null
        saveEnabled = false
        pendingRenderedItems = emptyList()
        player.pause()
        player.clearMediaItems()
    }

    /** Remove the previous book before publishing a live book's identity. */
    fun stage(book: String, items: List<MediaItem>) {
        clear()
        bookId = book
        pendingRenderedItems = items
    }

    fun load(book: String, items: List<MediaItem>, start: StartPosition) {
        bookId = null
        pendingRenderedItems = emptyList()
        player.setMediaItems(items, start.chapterIndex, start.positionMs)
        bookId = book
        saveEnabled = true
    }

    fun pauseForFallback(loadedBookId: String?) {
        if (loadedBookId == null || loadedBookId != bookId) return clear()
        // A fallback playlist has no listening position until the user plays it.
        saveEnabled = false
        player.pause()
        if (pendingRenderedItems.isNotEmpty()) {
            player.setMediaItems(pendingRenderedItems, 0, 0L)
            pendingRenderedItems = emptyList()
            player.prepare()
        }
    }

    fun select(loadedBookId: String?, media: Int, startMs: Long): Boolean {
        if (loadedBookId == null || bookId != loadedBookId) return false
        if (pendingRenderedItems.isNotEmpty()) {
            player.setMediaItems(pendingRenderedItems, media, startMs)
            pendingRenderedItems = emptyList()
        } else {
            if (media !in 0 until player.mediaItemCount) return false
            player.seekTo(media, startMs)
        }
        saveEnabled = true
        return true
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) saveEnabled = true
    }

    fun saveBookId(attached: Player?, loadedBookId: String?): String? =
        bookId?.takeIf { it == loadedBookId && attached === player && saveEnabled && player.mediaItemCount > 0 }
}
