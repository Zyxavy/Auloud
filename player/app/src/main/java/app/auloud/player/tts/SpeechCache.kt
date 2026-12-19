package app.auloud.player.tts

import java.io.File
import java.security.MessageDigest
import java.util.WeakHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal interface SpeechCache {
    fun get(bookId: String, key: String): SynthesizedAudio?
    fun put(bookId: String, key: String, audio: SynthesizedAudio)
    fun removeBook(bookId: String)
}

// The graph can outlive library deletion while a native call finishes. Invalidate
// its writes before removing rows, even if the same book is later imported again.
internal class SpeechSessions(private val storage: SpeechCache) {
    private val active = WeakHashMap<Session, Unit>()

    @Synchronized
    fun open(bookId: String): SpeechCache = Session(bookId).also { active[it] = Unit }

    @Synchronized
    fun remove(bookId: String) {
        active.keys.removeAll { it.id == bookId }
        storage.removeBook(bookId)
    }

    private inner class Session(val id: String) : SpeechCache {
        override fun get(bookId: String, key: String) = synchronized(this@SpeechSessions) {
            if (bookId == id && this in active) storage.get(id, key) else null
        }

        override fun put(bookId: String, key: String, audio: SynthesizedAudio) {
            synchronized(this@SpeechSessions) {
                if (bookId == id && this in active) storage.put(id, key, audio)
            }
        }

        override fun removeBook(bookId: String) = remove(bookId)
    }

    companion object {
        private var shared: SpeechSessions? = null

        @Synchronized
        fun inDirectory(cacheDir: File): SpeechSessions =
            shared ?: SpeechSessions(SqliteSpeechCache(File(cacheDir, "speech.db"))).also { shared = it }
    }
}

internal class CachedSpeechEngine(
    private val delegate: TtsEngine,
    private val cache: SpeechCache,
    private val bookId: String,
    private val modelIdentity: String,
) : TtsEngine by delegate {
    override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float): SynthesizedAudio {
        val key = speechDigest("raw-f32-v1", namespace, modelIdentity, voice.id, speed.toRawBits().toString(), text)
        currentCoroutineContext().ensureActive()
        cache.get(bookId, key)?.let { return it }
        val audio = delegate.synthesize(text, voice, speed)
        currentCoroutineContext().ensureActive()
        if (audio.samples.isNotEmpty() && audio.sampleRateHz > 0) cache.put(bookId, key, audio)
        return audio
    }
}

internal fun speechDigest(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray())
        digest.update(':'.code.toByte())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
