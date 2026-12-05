package app.auloud.player.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * RD4: service-to-UI snapshot of the book the playback service has loaded
 * (same-process, StreamSidMonitor / SleepTimerMonitor precedent). A
 * [StateFlow] so Compose can observe it; no IPC and no session commands.
 *
 * Set when a load succeeds, cleared when the book is abandoned or the
 * service is destroyed. The shell reads it to decide whether the Now
 * playing bar may connect a controller, so a fresh launch with nothing
 * loaded never binds or starts the service.
 *
 * API 24 safe: pure Kotlin.
 */
object LoadedBookMonitor {
    private val loaded = MutableStateFlow<String?>(null)

    val bookId: StateFlow<String?> get() = loaded

    fun set(bookId: String?) {
        loaded.value = bookId
    }

    fun clear() = set(null)
}
