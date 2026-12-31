package app.auloud.player.tts

/** One idle Android engine per service. Cancelled IO builds can overlap their successors. */
internal class StreamEnginePool(private val create: () -> StreamTtsDriver) {
    private var idle: StreamTtsDriver? = null
    private var closed = false
    private var serial = 0L

    fun acquire(): StreamTtsDriver {
        val engine: StreamTtsDriver?
        val prefix: String
        synchronized(this) {
            if (closed) throw kotlinx.coroutines.CancellationException("Playback service stopped")
            engine = idle
            idle = null
            prefix = "${++serial}/"
        }
        return Lease(engine ?: create(), prefix)
    }

    fun close() {
        val engine = synchronized(this) {
            closed = true
            idle.also { idle = null }
        }
        engine?.shutdown()
    }

    // A single owner (builder, then Main). Never forward a retired player's cleanup to a new lease.
    private inner class Lease(
        private var engine: StreamTtsDriver?,
        private val prefix: String,
    ) : StreamTtsDriver {
        @Volatile private var healthy = true
        private var stopped = true

        override val isReady get() = engine?.isReady == true
        override fun offlineVoiceNames() = engine?.offlineVoiceNames().orEmpty().also {
            if (it.isEmpty()) healthy = false
        }
        override fun defaultVoiceName() = engine?.defaultVoiceName()
        override fun rebind() = engine?.rebind() == true

        override fun setListener(listener: StreamTtsListener?) {
            // StreamCore restarts its attempt counter on each page. Android may send
            // old callbacks through the new listener even after stop() returns.
            engine?.setListener(if (listener == null) null else object : StreamTtsListener {
                override fun onStart(utteranceId: String) {
                    if (utteranceId.startsWith(prefix)) listener.onStart(utteranceId.drop(prefix.length))
                }
                override fun onDone(utteranceId: String) {
                    if (utteranceId.startsWith(prefix)) listener.onDone(utteranceId.drop(prefix.length))
                }
                override fun onError(utteranceId: String, failure: StreamFailure) {
                    if (!utteranceId.startsWith(prefix)) return
                    healthy = false
                    listener.onError(utteranceId.drop(prefix.length), failure)
                }
                override fun onRangeStart(utteranceId: String, start: Int, end: Int) {
                    if (utteranceId.startsWith(prefix)) listener.onRangeStart(utteranceId.drop(prefix.length), start, end)
                }
            })
        }

        override fun speak(
            text: String, systemVoiceName: String, speechRate: Float, volume: Float, utteranceId: String,
        ): Boolean {
            stopped = false
            val ok = engine?.speak(text, systemVoiceName, speechRate, volume, prefix + utteranceId) == true
            if (!ok) healthy = false
            return ok
        }

        override fun playSilence(durationMs: Long, utteranceId: String): Boolean {
            stopped = false
            return engine?.playSilence(durationMs, prefix + utteranceId) == true
        }

        override fun stop(): Boolean {
            if (stopped) return engine != null
            stopped = engine?.stop() == true
            if (!stopped) healthy = false
            return stopped
        }

        override fun shutdown() {
            val driver = engine ?: return
            engine = null
            driver.setListener(null)
            if (healthy && driver.isReady && (stopped || driver.stop())) {
                synchronized(this@StreamEnginePool) {
                    if (!closed && idle == null) {
                        idle = driver
                        return
                    }
                }
            }
            driver.shutdown()
        }
    }
}
