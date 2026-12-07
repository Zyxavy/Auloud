package app.auloud.player.playback

import app.auloud.player.tts.StreamTextRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * ST5: service-to-UI snapshot of the live voice position
 * (same-process, WP9/SleepTimerMonitor precedent).
 *
 * The stream player publishes every started sentence here; the
 * controller copies it into [PlaybackState.streamSid] on its regular
 * refresh, so no polling or IPC exists. Volatile writes only. Cleared
 * whenever the stream path stops, so a rendered book never reads a
 * stale sid (in-memory: process death clears it too).
 *
 * API 24 safe: pure Kotlin.
 */
object StreamSidMonitor {
    data class WordRange(val bookId: String, val chapterPos: Int, val text: StreamTextRange)

    private val _wordRange = MutableStateFlow<WordRange?>(null)
    val wordRange = _wordRange.asStateFlow()

    fun publishWordRange(bookId: String, chapterPos: Int, range: StreamTextRange?) {
        _wordRange.value = range?.let { WordRange(bookId, chapterPos, it) }
    }
    @Volatile
    var bookId: String? = null
        private set

    @Volatile
    var chapterPos: Int = -1
        private set

    @Volatile
    var sid: Int? = null
        private set

    /**
     * Reader currently on screen. A stream start for any other book is
     * discarded, even when its load finishes after the user moved on.
     */
    @Volatile
    var openedBookId: String? = null
        private set

    /** Record the reader that is now on screen. */
    fun opened(bookId: String) {
        openedBookId = bookId
    }

    /** Claim the stream before its first sentence starts (preparing UI). */
    fun start(bookId: String, chapterPos: Int) {
        this.bookId = bookId
        this.chapterPos = chapterPos
        sid = null
        _wordRange.value = null
    }

    fun publish(bookId: String, chapterPos: Int, sid: Int) {
        this.bookId = bookId
        this.chapterPos = chapterPos
        this.sid = sid
    }

    fun clear() {
        bookId = null
        chapterPos = -1
        sid = null
        _wordRange.value = null
    }
}
