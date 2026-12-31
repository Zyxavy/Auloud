package app.auloud.player.playback

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PdfSpeechStatus(
    val id: String,
    val speaking: PdfSpeaking? = null,
    val error: String? = null,
    val retryAvailable: Boolean = false,
) {
    val preparing: Boolean get() = speaking == null && error == null && !retryAvailable
    val hasControls: Boolean get() = error == null && (speaking != null || retryAvailable)
}

/** The intent contains only a one-use token. Neither the PDF nor its text crosses Binder. */
internal object PdfSpeechBridge {
    private var pending: Pair<String, PdfSpeechRequest>? = null
    private var active: PdfSpeechRequest? = null
    private var resumeStore: PdfSpeechResumeStore? = null
    private val status = MutableStateFlow<PdfSpeechStatus?>(null)
    val state = status.asStateFlow()
    private val persisted = MutableStateFlow<PdfSpeechResumeRecord?>(null)
    val lastAudible = persisted.asStateFlow()

    @Synchronized
    fun attachStore(store: PdfSpeechResumeStore?) {
        resumeStore = store
        persisted.value = store?.let { runCatching { it.load() }.getOrNull() }
    }

    @Synchronized
    fun persistedFor(sessionId: String?): PdfSpeechResumeRecord? {
        if (sessionId.isNullOrBlank()) return null
        return persisted.value?.takeIf { it.sessionId == sessionId }
    }

    @Synchronized
    fun clearResume(sessionId: String) {
        val store = resumeStore
        if (store != null) {
            runCatching { store.clearIfSession(sessionId) }
            persisted.value = runCatching { store.load() }.getOrNull()
        } else if (persisted.value?.sessionId == sessionId) {
            persisted.value = null
        }
    }

    @Synchronized
    fun offer(request: PdfSpeechRequest): String {
        pending?.second?.close()
        val token = UUID.randomUUID().toString()
        pending = token to request
        return token
    }

    @Synchronized
    fun discard(token: String) {
        val entry = pending?.takeIf { it.first == token } ?: return
        pending = null
        entry.second.close()
    }

    @Synchronized
    fun take(token: String): PdfSpeechRequest? {
        val request = pending?.takeIf { it.first == token }?.second ?: return null
        pending = null
        active?.close()
        active = request
        status.value = PdfSpeechStatus(request.id)
        return request
    }

    @Synchronized
    fun publish(request: PdfSpeechRequest, page: Int, sid: Int, text: String) {
        if (active !== request) return
        val audible = request.audible(page, sid, text) ?: return
        status.value = PdfSpeechStatus(request.id, audible)
        if (request.selectionOnly) return
        val record = pdfSpeechResumeRecord(request.id, request.pageCount, audible) ?: return
        val store = resumeStore
        if (store != null) {
            runCatching { store.save(record) }.onSuccess {
                persisted.value = record
            }
        }
    }

    @Synchronized
    fun timedOut(request: PdfSpeechRequest) {
        if (active === request) status.value = status.value?.copy(retryAvailable = true)
    }

    @Synchronized
    fun clear(request: PdfSpeechRequest) {
        request.close()
        if (active !== request) return
        active = null
        status.value = null
    }

    @Synchronized
    fun failed(request: PdfSpeechRequest, message: String) {
        if (active !== request) return
        clear(request)
        status.value = PdfSpeechStatus(request.id, error = message)
    }
}
