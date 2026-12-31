package app.auloud.player.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import app.auloud.player.settings.debugLog
import app.auloud.player.tts.MAX_TTS_SPEED
import app.auloud.player.tts.MIN_TTS_SPEED
import app.auloud.player.tts.NeuralStreamDriver
import app.auloud.player.tts.PauseUtterance
import app.auloud.player.tts.SpeakUtterance
import app.auloud.player.tts.StreamCore
import app.auloud.player.tts.StreamFailure
import app.auloud.player.tts.StreamSentence
import app.auloud.player.tts.StreamTextRange
import app.auloud.player.tts.StreamTtsDriver
import app.auloud.player.tts.StreamTtsListener
import app.auloud.player.tts.StreamUtterance
import app.auloud.player.tts.TtsRole
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * ST4: live-stream player inside [PlaybackService]: one chapter at a
 * time, spoken by the chapter driver, nothing saved.
 *
 * A [SimpleBasePlayer] subclass (confirmed in the pinned media3-common
 * 1.5.1 artifact, `docs/archive/v2/streaming.md` section 4), so the existing
 * `MediaSession`, notification, lock-screen and Bluetooth controls keep
 * working: play/pause/stop, chapter next/previous (via [StreamNavigator],
 * the service switches chapters), speed (re-queues at the new rate) and
 * volume (applies to subsequently spoken utterances, which is also the
 * sleep-timer fade path). Position is the 0-based sentence index and the
 * duration is unset: highlight and saves use [currentSid], never player
 * milliseconds (sentence-level design, D-133).
 *
 * Owns the [StreamCore] plus the driver feed: driver callbacks drive the
 * core synchronously (speak queuing never blocks, as in the ST0 spike)
 * and refill from it. Attempt ids make stale callbacks harmless. The
 * driver belongs to this player: [release] shuts it down.
 *
 * Device-only (framework + Media3); needs the tablet (ST7). Wake lock
 * rides the existing `WAKE_LOCK` permission; audio focus uses the
 * pre-26 stream-type form; any focus loss pauses (user resumes).
 *
 * The whole player is marked media3's `UnstableApi` (the base class
 * carries it, and Kotlin's `@OptIn` propagation does not apply to its
 * AndroidX Java meta-annotation); service functions touching stream
 * members carry the same marker, following the file's
 * `ExperimentalMaterial3Api` precedent in spirit.
 *
 * Handler futures use media3's own Guava (`Futures.immediateFuture`,
 * D-135): the class ships with media3 at runtime, so this adds no
 * dependency and pins none.
 */
@UnstableApi
class StreamPlayer(
    appContext: Context,
    private val driver: StreamTtsDriver,
    private val navigator: StreamNavigator,
    private val callbacks: StreamPlayerCallbacks,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val appContext = appContext.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val wakeLock: PowerManager.WakeLock = (
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        ).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Auloud:stream").apply {
        setReferenceCounted(false)
    }

    private val timerScope = CoroutineScope(Dispatchers.Main.immediate)
    private val watchdog = if (driver is NeuralStreamDriver) null else SystemSpeechWatchdog(
        timerScope, ::speedFor, ::onSpeechTimeout,
    )

    private fun onSpeechTimeout() {
        val sid = pauseSpeaking() ?: return
        _currentSid.value = sid
        positionIndex = (indexBySid[sid] ?: 0).toLong()
        callbacks.onSpeechTimeout(sid)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var core: StreamCore? = null
    private var input: StreamChapterInput? = null
    private var indexBySid: Map<Int, Int> = emptyMap()
    private var playing = false
    private var ended = false

    /** True from chapter end until the service starts the next chapter or [finishAdvance]. */
    var advancing = false
        private set

    /** True while speaking (false after a refused focus request). */
    val isSpeaking: Boolean get() = playing
    private var volume = 1.0f
    private var defaultRate = 1.0f
    private var positionIndex = 0L
    private var released = false
    private var retired = false

    // Keep reporting buffering through the media session until the next player attaches.
    fun retire() {
        if (retired || released) return
        retired = true
        try {
            if (!advancing) pauseSpeaking()
        } finally {
            driver.shutdownSafely()
        }
    }

    private val _currentSid = MutableStateFlow<Int?>(null)
    /** Follows the voice (ST5 highlight, service saves); null when idle. */
    val currentSid: StateFlow<Int?> = _currentSid
    private var wordUtteranceId: String? = null

    /** Sentences in the loaded chapter (0 when nothing loaded). */
    val chapterSize: Int get() = input?.sentences?.size ?: 0

    private val focusPolicy = StreamFocusPolicy()

    internal val holdsWakeLock: Boolean get() = wakeLock.isHeld
    internal var observeFocus: ((Int) -> Unit)? = null

    internal val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (retired || released) return@OnAudioFocusChangeListener
        observeFocus?.invoke(change)
        // Focus callbacks arrive on the main looper (default for this overload).
        when (focusPolicy.onChange(change, playing)) {
            // Volume rides on each queued utterance, so requeue to apply it now.
            StreamFocusPolicy.Action.Duck, StreamFocusPolicy.Action.Unduck -> if (playing) {
                stopQueuedSpeech()
                feed(core?.requeue().orEmpty())
            }
            StreamFocusPolicy.Action.Pause -> {
                Log.i(TAG, "pausing (focus-transient)")
                pauseSpeaking(keepFocus = true)
            }
            StreamFocusPolicy.Action.PauseForGood -> pauseForInterruption("focus-loss")
            StreamFocusPolicy.Action.Resume -> if (!released) startSpeaking()
            StreamFocusPolicy.Action.None -> Unit
        }
    }

    internal val noisyReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            pauseForInterruption("noisy-audio")
        }
    }
    private var noisyRegistered = false

    init {
        driver.setListener(PostedStreamListener(mainHandler::post, object : StreamTtsListener {
            override fun onStart(utteranceId: String) {
                // Timing probe: ids are "s<attempt>:<sid>[:p|:h]", never text.
                debugLog(TAG) { "utterance start id=$utteranceId t=${SystemClock.elapsedRealtime()}" }
                if (released || retired) return
                core?.onStart(utteranceId)?.let {
                    clearWordRange()
                    _currentSid.value = it
                    positionIndex = (indexBySid[it] ?: 0).toLong()
                    callbacks.onSidChanged(it)
                }
                watchdog?.observe(core)
            }

            override fun onDone(utteranceId: String) {
                debugLog(TAG) { "utterance done id=$utteranceId t=${SystemClock.elapsedRealtime()}" }
                if (released || retired) return
                if (wordUtteranceId == utteranceId) clearWordRange()
                val refill = core?.onDone(utteranceId).orEmpty()
                feed(refill)
                if (core?.status == StreamCore.Status.Done) onChapterDone()
            }

            override fun onError(utteranceId: String, failure: StreamFailure) {
                debugLog(TAG) { "utterance error id=$utteranceId t=${SystemClock.elapsedRealtime()}" }
                if (released || retired) return
                if (wordUtteranceId == utteranceId) clearWordRange()
                failUtterance(utteranceId, failure)
            }

            override fun onRangeStart(utteranceId: String, start: Int, end: Int) {
                if (released || retired || !playing) return
                val range = core?.onRangeStart(utteranceId, start, end)
                if (range == null) {
                    if (wordUtteranceId == utteranceId) clearWordRange()
                    return
                }
                wordUtteranceId = utteranceId
                callbacks.onWordRange(range)
            }
        }))
    }

    // -- loading ----------------------------------------------------------

    /**
     * Load a chapter paused at [StreamChapterInput.startSid] (unknown sids
     * refuse: returns false and loads nothing).
     */
    fun load(chapter: StreamChapterInput): Boolean {
        if (released) return false
        stopQueuedSpeech()
        // Pauses scale with the clamped rate the driver actually speaks at.
        val fresh = StreamCore(chapter.sentences, chapter.volumes, chapter.pausesAfterSid) { role ->
            speedFor(role).coerceIn(MIN_TTS_SPEED, MAX_TTS_SPEED)
        }
        if (fresh.start(chapter.startSid).isEmpty() && chapter.sentences.isNotEmpty()) {
            return false
        }
        input = chapter
        indexBySid = firstIndexBySid(chapter.sentences)
        core = fresh
        playing = false
        ended = false
        advancing = false
        positionIndex = (indexBySid[chapter.startSid] ?: 0).toLong()
        _currentSid.value = null
        registerNoisy()
        invalidateState()
        return true
    }

    // -- Player handlers --------------------------------------------------

    override fun getState(): State {
        val chapter = input
        val item = MediaItemData.Builder(ITEM_UID).setMediaItem(
            MediaItem.Builder()
                .setMediaId(ITEM_UID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(chapter?.title ?: "")
                        .setArtist(chapter?.bookTitle ?: "")
                        .build()
                )
                .build()
        ).setIsSeekable(true).build()
        return State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder()
                    .add(COMMAND_PLAY_PAUSE)
                    .add(COMMAND_STOP)
                    .add(COMMAND_RELEASE)
                    .add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    .add(COMMAND_SEEK_TO_NEXT)
                    .add(COMMAND_SEEK_TO_PREVIOUS)
                    .add(COMMAND_SET_SPEED_AND_PITCH)
                    .add(COMMAND_SET_VOLUME)
                    .add(COMMAND_GET_VOLUME)
                    .add(COMMAND_GET_TIMELINE)
                    .add(COMMAND_GET_CURRENT_MEDIA_ITEM)
                    .add(COMMAND_GET_METADATA)
                    .build()
            )
            .setPlayWhenReady(
                StreamReport.playWhenReady(playing, advancing),
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
            )
            .setPlaybackState(StreamReport.playbackState(chapter != null, ended, advancing))
            .setPlaybackParameters(PlaybackParameters(defaultRate, 1.0f))
            .setVolume(volume)
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(
                object : PositionSupplier {
                    override fun get(): Long = positionIndex
                }
            )
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (released || retired) return Futures.immediateFuture(null)
        if (playWhenReady) startSpeaking() else pauseSpeaking()
        return Futures.immediateFuture(null)
    }

    override fun handleStop(): ListenableFuture<*> {
        if (!released) {
            if (!retired) pauseSpeaking()
            callbacks.onStopped()
        }
        return Futures.immediateFuture(null)
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        if (released || retired) return Futures.immediateFuture(null)
        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT -> navigator.onNextChapter()
            COMMAND_SEEK_TO_PREVIOUS -> navigator.onPreviousChapter()
            else -> seekSentence(positionMs.coerceAtLeast(0L))
        }
        return Futures.immediateFuture(null)
    }

    fun stepSentence(direction: Int) {
        if (!released && !retired && !advancing) seekSentence(positionIndex + direction)
    }

    private fun seekSentence(index: Long) {
        val chapter = input ?: return
        if (index < 0 || index >= chapter.sentences.size) return
        val target = chapter.sentences[index.toInt()]
        stopQueuedSpeech()
        // The core is terminal after the last sentence, so reload before seeking.
        if (ended && !load(chapter.copy(startSid = target.sid))) return
        positionIndex = index
        _currentSid.value = target.sid
        if (!playing) callbacks.onPausedSeek(target.sid)
        feed(core?.seek(target.sid, play = playing).orEmpty())
        invalidateState()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        if (released || retired) return Futures.immediateFuture(null)
        defaultRate = playbackParameters.speed
        // Speed lives in the driver feed, so re-queue at the new rate
        // (same rule as the core's speed change).
        if (playing) {
            stopQueuedSpeech()
            feed(core?.requeue().orEmpty())
        }
        invalidateState()
        return Futures.immediateFuture(null)
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        if (!released) {
            this.volume = volume.coerceIn(0.0f, 1.0f)
            invalidateState()
        }
        return Futures.immediateFuture(null)
    }

    override fun handleRelease(): ListenableFuture<*> {
        cleanup()
        return Futures.immediateFuture(null)
    }

    /** No next chapter followed: report the real end of the book. */
    fun finishAdvance() {
        if (released || !advancing) return
        advancing = false
        invalidateState()
    }

    // -- feed -------------------------------------------------------------

    /**
     * FP1: timeout-free acquire (a 10-minute timeout cannot cover long
     * chapters); the lock is held only while speaking and released on
     * every exit path (pause, chapter done, failure, release), each
     * guarded by isHeld.
     */
    @android.annotation.SuppressLint("WakelockTimeout")
    private fun startSpeaking() {
        if (retired) return
        val chapter = input
        val stream = core
        if (chapter == null || stream == null) return
        // Already speaking (tap-to-jump seeks, then plays): a second start would requeue and double-feed the driver.
        if (playing) return
        if (ended) {
            // Play after the chapter end restarts it from the top.
            load(chapter.copy(startSid = chapter.sentences.firstOrNull()?.sid ?: 0))
            return startSpeaking()
        }
        if (!requestFocus()) {
            // Refused: stay paused instead of talking over another app.
            playing = false
            invalidateState()
            return
        }
        wakeLock.acquire()
        val first = when (stream.status) {
            StreamCore.Status.Paused -> stream.resume()
            StreamCore.Status.Playing -> stream.requeue()
            else -> emptyList()
        }
        playing = true
        ended = false
        feed(first)
        invalidateState()
    }

    private fun pauseSpeaking(keepFocus: Boolean = false): Int? {
        playing = false
        advancing = false
        stopQueuedSpeech()
        val resumeSid = core?.pause()
        if (!keepFocus) {
            focusPolicy.reset()
            abandonFocus()
        }
        if (wakeLock.isHeld) wakeLock.release()
        invalidateState()
        return resumeSid
    }

    private fun pauseForInterruption(reason: String) {
        if (!playing) return
        Log.i(TAG, "pausing ($reason)")
        pauseSpeaking()
    }

    private fun clearWordRange() {
        if (wordUtteranceId == null) return
        wordUtteranceId = null
        callbacks.onWordRange(null)
    }

    private fun stopQueuedSpeech() {
        watchdog?.cancel()
        debugLog(TAG) { "queue reset" }
        clearWordRange()
        try {
            driver.stop()
        } catch (error: RuntimeException) {
            Log.w(TAG, "driver stop failed: ${error.message}")
        }
    }

    private fun failUtterance(id: String, failure: StreamFailure = StreamFailure.Transient) {
        val stream = core ?: return
        if (stream.status != StreamCore.Status.Playing) return
        val refill = stream.onError(id, fatal = driver is NeuralStreamDriver || failure != StreamFailure.Transient)
        when (stream.status) {
            StreamCore.Status.Failed -> {
                stopQueuedSpeech()
                onStreamFailed(failure)
            }
            StreamCore.Status.Done -> onChapterDone()
            else -> feed(refill)
        }
    }

    private fun feed(plan: List<StreamUtterance>) {
        val chapter = input ?: return
        plan.forEach { utterance ->
            if (!playing) return
            try {
                queue(chapter, utterance)
            } catch (_: OutOfMemoryError) {
                failUtterance(utterance.id, StreamFailure.Allocation)
            } catch (_: UnsatisfiedLinkError) {
                failUtterance(utterance.id, StreamFailure.NativeLinkage)
            }
        }
        if (playing) watchdog?.observe(core)
    }

    private fun queue(chapter: StreamChapterInput, utterance: StreamUtterance) {
        when (utterance) {
            is SpeakUtterance -> {
                val rate = speedFor(utterance.role)
                val gain = volume * focusPolicy.volumeFactor
                val override = chapter.voiceOverrides[utterance.sid]
                val usedOverride = override != null && driver.speak(
                    utterance.text, override, rate, gain.coerceIn(0.0f, 1.0f), utterance.id,
                )
                val ok = usedOverride || driver.speak(
                    utterance.text,
                    chapter.voiceNames[utterance.role].orEmpty(),
                    rate,
                    (utterance.volume * gain).coerceIn(0.0f, 1.0f),
                    utterance.id,
                )
                debugLog(TAG) {
                    val voice = if (usedOverride) override else chapter.voiceNames[utterance.role]
                    "queue id=${utterance.id} role=${utterance.role} voice=${voice.hashCode()} " +
                        "override=$usedOverride ok=$ok"
                }
                if (!ok) failUtterance(utterance.id)
            }
            is PauseUtterance -> {
                if (!driver.playSilence(utterance.durationMs, utterance.id)) {
                    failUtterance(utterance.id)
                }
            }
        }
    }

    private fun speedFor(role: TtsRole): Float =
        (input?.speeds?.get(role) ?: 1.0f) * defaultRate

    private fun onChapterDone() {
        playing = false
        ended = true
        advancing = true
        abandonFocus()
        if (wakeLock.isHeld) wakeLock.release()
        invalidateState()
        callbacks.onChapterDone()
    }

    private fun onStreamFailed(failure: StreamFailure) {
        playing = false
        abandonFocus()
        if (wakeLock.isHeld) wakeLock.release()
        invalidateState()
        callbacks.onStreamFailed(failure)
    }

    // -- platform glue ----------------------------------------------------

    private fun requestFocus(): Boolean {
        @Suppress("DEPRECATION")
        return audioManager.requestAudioFocus(
            focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
        ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        @Suppress("DEPRECATION")
        audioManager.abandonAudioFocus(focusListener)
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        try {
            appContext.registerReceiver(
                noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            )
            noisyRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun cleanup() {
        released = true
        timerScope.cancel()
        playing = false
        if (!retired) {
            try {
                stopQueuedSpeech()
            } finally {
                driver.shutdownSafely()
            }
        }
        abandonFocus()
        try {
            if (wakeLock.isHeld) wakeLock.release()
        } catch (_: Exception) {
        }
        if (noisyRegistered) {
            try {
                appContext.unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {
            }
            noisyRegistered = false
        }
    }

    companion object {
        private const val TAG = "AuloudStream"
        private const val ITEM_UID = "stream-chapter"
    }
}

/** A2: what the player reports; advancing (next chapter pending) must not look ended. */
internal object StreamReport {
    fun playbackState(hasChapter: Boolean, ended: Boolean, advancing: Boolean): Int = when {
        !hasChapter -> Player.STATE_IDLE
        advancing -> Player.STATE_BUFFERING
        ended -> Player.STATE_ENDED
        else -> Player.STATE_READY
    }

    fun playWhenReady(playing: Boolean, advancing: Boolean): Boolean = playing || advancing
}

/** Sentence index per sid; the first occurrence wins for a duplicate sid. */
internal fun firstIndexBySid(sentences: List<StreamSentence>): Map<Int, Int> {
    val map = HashMap<Int, Int>(sentences.size)
    sentences.forEachIndexed { i, s -> map.putIfAbsent(s.sid, i) }
    return map
}

/**
 * A1: TTS engines call back on binder threads; media3 and [StreamCore] need
 * the main thread, so every callback is posted through [post] (main looper).
 */
class PostedStreamListener(
    private val post: (Runnable) -> Unit,
    private val delegate: StreamTtsListener,
) : StreamTtsListener {
    override fun onStart(utteranceId: String) { post(Runnable { delegate.onStart(utteranceId) }) }
    override fun onDone(utteranceId: String) { post(Runnable { delegate.onDone(utteranceId) }) }
    override fun onError(utteranceId: String, failure: StreamFailure) {
        post(Runnable { delegate.onError(utteranceId, failure) })
    }
    override fun onRangeStart(utteranceId: String, start: Int, end: Int) {
        post(Runnable { delegate.onRangeStart(utteranceId, start, end) })
    }
}

/**
 * ST4: chapter stepping for the stream player (the service switches
 * players at the boundary; the player only asks).
 */
interface StreamNavigator {
    fun onNextChapter()
    fun onPreviousChapter()
}

/** ST4: service-side stream outcomes (advance or message, then save). */
interface StreamPlayerCallbacks {
    fun onChapterDone()
    fun onStreamFailed(failure: StreamFailure = StreamFailure.Transient)
    fun onSpeechTimeout(sid: Int) {}

    /** Every started sentence (service publishes [StreamSidMonitor]). */
    fun onSidChanged(sid: Int)
    fun onPausedSeek(sid: Int) {}
    fun onWordRange(range: StreamTextRange?) {}
    fun onStopped() {}
}

/**
 * ST5: stable facade over [StreamPlayer] so the service never names the
 * unstable subclass (or its members) and stays marker-free. Everything
 * here forwards; the player owns the core, the driver and the feed.
 */
@UnstableApi
class StreamVoice(
    appContext: Context,
    driver: StreamTtsDriver,
    navigator: StreamNavigator,
    callbacks: StreamPlayerCallbacks,
) {
    private val player = StreamPlayer(appContext, driver, navigator, callbacks)

    /** The session-facing player (stable `Player`, never the subclass). */
    fun asPlayer(): Player = player

    fun load(chapter: StreamChapterInput): Boolean = player.load(chapter)

    val isAdvancing: Boolean get() = player.advancing

    val isSpeaking: Boolean get() = player.isSpeaking

    fun finishAdvance() = player.finishAdvance()

    internal fun retire() = player.retire()

    fun play() {
        player.play()
    }

    fun stepSentence(direction: Int) = player.stepSentence(direction)

    val currentSid: StateFlow<Int?> get() = player.currentSid

    val chapterSize: Int get() = player.chapterSize

    fun release() {
        player.release()
    }
}

/**
 * ST4: one streamable chapter with everything the feed needs.
 * Top-level (stable) so callers never touch the player's unstable type.
 */
data class StreamChapterInput(
    val sentences: List<StreamSentence>,
    val startSid: Int,
    val voiceNames: Map<TtsRole, String>,
    val speeds: Map<TtsRole, Float>,
    val volumes: Map<TtsRole, Float>,
    val pausesAfterSid: Map<Int, Long>,
    val title: String,
    val bookTitle: String,
    val voiceOverrides: Map<Int, String> = emptyMap(),
)
