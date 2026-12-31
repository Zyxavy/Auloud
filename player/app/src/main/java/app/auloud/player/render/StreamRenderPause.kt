package app.auloud.player.render

import kotlinx.coroutines.Job

/** D-134. A stream may resume only the render loop that accepted its pause. */
internal class StreamRenderPause {
    private data class Owner(val book: String, val loop: Job)
    @Volatile private var owner: Owner? = null

    fun claim(book: String, loop: Job?): Boolean {
        if (loop == null || !loop.isActive) return false
        owner = Owner(book, loop)
        return true
    }

    fun clear() {
        owner = null
    }

    suspend fun takeAfterPause(book: String, loop: Job?): Boolean {
        val claimed = owner ?: return false
        if (claimed.book != book || claimed.loop !== loop) return false
        // A replacement can fail before the renderer finishes the current sentence.
        claimed.loop.join()
        if (owner !== claimed) return false
        clear()
        return true
    }
}
