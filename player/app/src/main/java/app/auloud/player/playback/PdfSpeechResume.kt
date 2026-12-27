package app.auloud.player.playback

import android.content.Context
import android.content.SharedPreferences
import app.auloud.player.reader.PdfSelection
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Persisted identity of the last audible PDF preview sentence.
 * Contains only session/page/range coordinates and SHA-256 digests, never raw PDF text.
 */
internal data class PdfSpeechResumeRecord(
    val sessionId: String,
    val page: Int,
    val sid: Int,
    val pageCount: Int,
    val rangeStart: Int,
    val rangeEnd: Int,
    val pageHash: String,
    val sentenceHash: String
)

internal interface PdfSpeechResumeStore {
    fun load(): PdfSpeechResumeRecord?
    fun loadFor(sessionId: String): PdfSpeechResumeRecord? =
        load()?.takeIf { it.sessionId == sessionId }
    fun save(record: PdfSpeechResumeRecord)
    fun clear()
    fun clearIfSession(sessionId: String) {
        if (load()?.sessionId == sessionId) clear()
    }
}

/**
 * Single-record SharedPreferences store for the last audible PDF preview sentence.
 * Kept separate from viewport and recent-document preferences. API 24 safe.
 */
internal class PrefsPdfSpeechResumeStore(
    private val prefs: SharedPreferences
) : PdfSpeechResumeStore {
    private val lock = Any()

    override fun load(): PdfSpeechResumeRecord? = synchronized(lock) {
        runCatching {
            if (prefs.getInt(KEY_VERSION, -1) != FORMAT_VERSION) return@runCatching null
            val sessionId = prefs.getString(KEY_SESSION_ID, null)?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val pageCount = prefs.getInt(KEY_PAGE_COUNT, -1)
            val page = prefs.getInt(KEY_PAGE, -1)
            val sid = prefs.getInt(KEY_SID, -1)
            val rangeStart = prefs.getInt(KEY_RANGE_START, -1)
            val rangeEnd = prefs.getInt(KEY_RANGE_END, -1)
            val pageHash = prefs.getString(KEY_PAGE_HASH, null) ?: return@runCatching null
            val sentenceHash = prefs.getString(KEY_SENTENCE_HASH, null) ?: return@runCatching null
            if (pageCount < 1 || page !in 1..pageCount || sid < 1) return@runCatching null
            if (rangeStart < 0 || rangeEnd < rangeStart) return@runCatching null
            if (!isSha256Hex(pageHash) || !isSha256Hex(sentenceHash)) return@runCatching null
            PdfSpeechResumeRecord(
                sessionId = sessionId,
                page = page,
                sid = sid,
                pageCount = pageCount,
                rangeStart = rangeStart,
                rangeEnd = rangeEnd,
                pageHash = pageHash,
                sentenceHash = sentenceHash
            )
        }.getOrNull()
    }

    override fun save(record: PdfSpeechResumeRecord) = synchronized(lock) {
        require(record.sessionId.isNotBlank())
        require(record.pageCount >= 1 && record.page in 1..record.pageCount && record.sid >= 1)
        require(record.rangeStart >= 0 && record.rangeEnd >= record.rangeStart)
        require(isSha256Hex(record.pageHash) && isSha256Hex(record.sentenceHash))
        // Always replace atomically so preferences hold at most one current record.
        prefs.edit()
            .clear()
            .putInt(KEY_VERSION, FORMAT_VERSION)
            .putString(KEY_SESSION_ID, record.sessionId)
            .putInt(KEY_PAGE, record.page)
            .putInt(KEY_SID, record.sid)
            .putInt(KEY_PAGE_COUNT, record.pageCount)
            .putInt(KEY_RANGE_START, record.rangeStart)
            .putInt(KEY_RANGE_END, record.rangeEnd)
            .putString(KEY_PAGE_HASH, record.pageHash)
            .putString(KEY_SENTENCE_HASH, record.sentenceHash)
            .apply()
    }

    override fun clear() = synchronized(lock) {
        prefs.edit().clear().apply()
    }

    override fun clearIfSession(sessionId: String) = synchronized(lock) {
        if (load()?.sessionId == sessionId) {
            prefs.edit().clear().apply()
        }
    }

    companion object {
        const val PREFS_NAME = "pdf-preview-speech"
        private const val FORMAT_VERSION = 1
        private const val KEY_VERSION = "version"
        private const val KEY_SESSION_ID = "session_id"
        private const val KEY_PAGE = "page"
        private const val KEY_SID = "sid"
        private const val KEY_PAGE_COUNT = "page_count"
        private const val KEY_RANGE_START = "range_start"
        private const val KEY_RANGE_END = "range_end"
        private const val KEY_PAGE_HASH = "page_hash"
        private const val KEY_SENTENCE_HASH = "sentence_hash"

        fun fromContext(context: Context): PrefsPdfSpeechResumeStore {
            val appContext = context.applicationContext ?: context
            return PrefsPdfSpeechResumeStore(
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
        }
    }
}

internal fun pdfSpeechResumeRecord(
    sessionId: String,
    pageCount: Int,
    speaking: PdfSpeaking
): PdfSpeechResumeRecord? {
    if (sessionId.isBlank() || pageCount < 1 || speaking.page !in 1..pageCount || speaking.sid < 1) {
        return null
    }
    val range = speaking.range
    if (range.isEmpty() || range.first < 0 || range.last >= speaking.text.length) return null
    val sentence = speaking.text.substring(range)
    if (sentence.isBlank()) return null
    return PdfSpeechResumeRecord(
        sessionId = sessionId,
        page = speaking.page,
        sid = speaking.sid,
        pageCount = pageCount,
        rangeStart = range.first,
        rangeEnd = range.last,
        pageHash = sha256Hex(speaking.text),
        sentenceHash = sha256Hex(sentence)
    )
}

internal fun pdfPreviewResumeCandidate(
    sessionId: String?,
    status: PdfSpeechStatus?,
    persisted: PdfSpeechResumeRecord?
): PdfSpeechResumeRecord? {
    if (sessionId.isNullOrBlank() || persisted == null || persisted.sessionId != sessionId) return null
    val activeForSession = status != null && status.id == sessionId && status.error == null
    return if (activeForSession) null else persisted
}

internal sealed interface PdfSpeechResumeCheck {
    data class Verified(
        val page: PdfSpeechPage,
        val pageCount: Int,
        val pageNumber: Int,
        val sid: Int
    ) : PdfSpeechResumeCheck

    data class Mismatch(val message: String) : PdfSpeechResumeCheck
    data class Unavailable(val message: String) : PdfSpeechResumeCheck
}

internal sealed interface PdfSpeechResumeOutcome {
    data object Started : PdfSpeechResumeOutcome
    data object Superseded : PdfSpeechResumeOutcome
    data class Mismatch(val message: String) : PdfSpeechResumeOutcome
    data class Unavailable(val message: String) : PdfSpeechResumeOutcome
    data class Denied(val message: String) : PdfSpeechResumeOutcome
}

internal const val PDF_RESUME_MISMATCH_MESSAGE =
    "Saved listening position no longer matches this PDF. Select text or reselect the file."

internal suspend fun verifyPdfSpeechResume(
    sessionId: String,
    record: PdfSpeechResumeRecord,
    readPageCount: suspend () -> Int,
    extractSelection: suspend (Int) -> PdfSelection
): PdfSpeechResumeCheck {
    if (sessionId.isBlank() || record.sessionId != sessionId) {
        return PdfSpeechResumeCheck.Mismatch(PDF_RESUME_MISMATCH_MESSAGE)
    }
    val actualPageCount = try {
        readPageCount()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        return PdfSpeechResumeCheck.Unavailable("This PDF is protected or access was lost.")
    } catch (_: OutOfMemoryError) {
        return PdfSpeechResumeCheck.Unavailable("Not enough memory to resume listening.")
    } catch (_: Exception) {
        return PdfSpeechResumeCheck.Unavailable("Cannot read this PDF. Check access or reselect it.")
    }
    if (actualPageCount < 1 || actualPageCount != record.pageCount || record.page !in 1..actualPageCount) {
        return PdfSpeechResumeCheck.Mismatch(PDF_RESUME_MISMATCH_MESSAGE)
    }
    val selection = try {
        extractSelection(record.page)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        return PdfSpeechResumeCheck.Unavailable("Text access is restricted on page ${record.page}.")
    } catch (_: OutOfMemoryError) {
        return PdfSpeechResumeCheck.Unavailable("Not enough memory to read page ${record.page}.")
    } catch (_: IllegalArgumentException) {
        return PdfSpeechResumeCheck.Mismatch(PDF_RESUME_MISMATCH_MESSAGE)
    } catch (_: Exception) {
        return PdfSpeechResumeCheck.Unavailable("Could not read page ${record.page}.")
    }
    if (selection.uncertain || selection.text.isBlank() || selection.sentenceRanges.isEmpty()) {
        return PdfSpeechResumeCheck.Mismatch(PDF_RESUME_MISMATCH_MESSAGE)
    }
    val page = try {
        PdfSpeechPage.from(selection)
    } catch (_: Exception) {
        null
    } ?: return PdfSpeechResumeCheck.Mismatch(PDF_RESUME_MISMATCH_MESSAGE)
    if (!page.matchesRecord(record)) {
        return PdfSpeechResumeCheck.Mismatch(PDF_RESUME_MISMATCH_MESSAGE)
    }
    return PdfSpeechResumeCheck.Verified(
        page = page,
        pageCount = actualPageCount,
        pageNumber = record.page,
        sid = record.sid
    )
}

internal suspend fun resumePdfSpeech(
    sessionId: String,
    record: PdfSpeechResumeRecord,
    readPageCount: suspend () -> Int,
    extractSelection: suspend (Int) -> PdfSelection,
    extractPage: suspend (Int) -> PdfSpeechPage?,
    runIfValid: (() -> Unit) -> Unit = { it() },
    isAlreadyActive: () -> Boolean = {
        PdfSpeechBridge.state.value?.let { it.id == sessionId && it.error == null } == true
    },
    clearMismatch: (String) -> Unit = PdfSpeechBridge::clearResume,
    offer: (PdfSpeechRequest) -> String = PdfSpeechBridge::offer,
    discard: (String) -> Unit = PdfSpeechBridge::discard,
    startService: (String) -> Boolean
): PdfSpeechResumeOutcome {
    return when (val check = verifyPdfSpeechResume(sessionId, record, readPageCount, extractSelection)) {
        is PdfSpeechResumeCheck.Mismatch -> {
            clearMismatch(sessionId)
            PdfSpeechResumeOutcome.Mismatch(check.message)
        }
        is PdfSpeechResumeCheck.Unavailable -> PdfSpeechResumeOutcome.Unavailable(check.message)
        is PdfSpeechResumeCheck.Verified -> {
            currentCoroutineContext().ensureActive()
            val request = PdfSpeechRequest(
                id = sessionId,
                page = check.pageNumber,
                sid = check.sid,
                pageCount = check.pageCount,
                initial = check.page,
                extract = extractPage
            )
            var attempted = false
            var started = false
            runIfValid {
                if (!isAlreadyActive()) {
                    attempted = true
                    val token = offer(request)
                    started = startService(token)
                    if (!started) discard(token)
                }
            }
            if (!started) request.close()
            when {
                started -> PdfSpeechResumeOutcome.Started
                !attempted -> PdfSpeechResumeOutcome.Superseded
                else -> PdfSpeechResumeOutcome.Denied("Could not start playback. Try Resume listening again.")
            }
        }
    }
}

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

internal fun sha256Hex(text: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        out[i * 2] = HEX_DIGITS[v ushr 4]
        out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
    }
    return String(out)
}

private fun isSha256Hex(value: String): Boolean {
    if (value.length != 64) return false
    for (i in 0 until 64) {
        val c = value[i]
        if (c !in '0'..'9' && c !in 'a'..'f') return false
    }
    return true
}
