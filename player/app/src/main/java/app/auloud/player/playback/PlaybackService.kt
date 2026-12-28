package app.auloud.player.playback

import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.auloud.player.BuildConfig
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.AuloudDatabase
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressRepository
import app.auloud.player.data.RoomLibraryRepository
import app.auloud.player.data.RoomProgressRepository
import app.auloud.player.render.ChapterMediaMap
import app.auloud.player.render.JavaFileRenderIo
import app.auloud.player.render.RenderJobState
import app.auloud.player.render.RenderService
import app.auloud.player.render.RenderServicePolicy
import app.auloud.player.render.RenderStateStore
import app.auloud.player.settings.PrefsReaderModeStore
import app.auloud.player.settings.debugLog
import app.auloud.player.tts.AndroidStreamTtsDriver
import app.auloud.player.tts.StreamEnginePool
import app.auloud.player.tts.neuralStreamDriver
import app.auloud.player.tts.scanAppModelPacks
import app.auloud.player.tts.BookSpeech
import app.auloud.player.tts.SpeechSessions
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.FrameworkSafBackend
import app.auloud.player.storage.RoutingBundleStorage
import app.auloud.player.storage.SafBundleStorage
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val STEP_LIVE_SENTENCE = "app.auloud.player.STEP_LIVE_SENTENCE"

/**
 * WP6: foreground playback service, the core of Slice 1.
 *
 * One [MediaItem] per rendered manifest chapter (book title as artist, cover as
 * artwork) via `setMediaItems(items, chapterIndex, positionMs)`, starting
 * from the saved [app.auloud.player.data.ProgressEntity]. IN9: unrendered
 * (`none`) books are refused shaped in [BookPreparer.prepare]
 * ([PlaybackQueue.gateFor]) and never reach `setMediaItems`. RN8:
 * partially rendered (`partial`) books load their rendered subset through
 * the explicit chapter-to-media mapping (saves convert back to manifest
 * chapter positions; the end of the rendered portion surfaces a stop
 * message instead of a finished save). The notification
 * (play/pause, previous, next) comes from Media3's default provider; there
 * is no custom notification code here.
 *
 * Start it with `startService()` carrying [PlaybackIntents.EXTRA_BOOK_ID] (API 24 has no
 * `startForegroundService`; the service enters the foreground via Media3's
 * notification once playing). An already-loaded book is a no-op; anything
 * unrecoverable (unknown book, bad manifest, unreadable storage) is logged
 * and stops the service without crashing.
 *
 * Progress (chapter index + position ms) is saved via [ProgressRepository]
 * every 5 s while playing, on pause, on chapter change
 * (`onMediaItemTransition`), on task-removed and in `onDestroy`. A corrupt
 * chapter file is skipped with a transient message (CP4, via
 * [SkipNoticeMonitor]); repeated back-to-back failures pause with a
 * "storage unavailable" message instead of looping the playlist. At the
 * end of the final chapter the finished position is saved and playback
 * stops.
 *
 * Collaborators (each owns one seam, all on the main thread): [StreamSession]
 * (live-stream path and chapter routing), [ProgressSaver] / [ProgressRecorder]
 * (progress writes and what to write), [RenderedPlayerListener], [SleepController],
 * [BookPreparer] (IO half of a load) and [StreamChapterBuilder].
 *
 * Depends on WP2 (parser), WP3 ([BundleStorage]) and WP4 (repositories)
 * as-is. Player-screen controls and the `MediaController` wrapper arrive in
 * WP7; speed control and the sleep timer are Slice 3.
 *
 * ST4/ST5: the service hosts the live-stream path through the stable
 * [StreamVoice] facade, whose implementation drives media3's unstable
 * player surface — so the whole service carries media3's `UnstableApi`
 * marker (one annotation; per-function markers would propagate to every
 * caller anyway). Nothing else changes about the rendered path.
 */
@UnstableApi
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null

    private fun buildSession(player: Player): MediaSession = MediaSession.Builder(this, player)
        .setCallback(object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                if (controller.uid != applicationInfo.uid) return super.onConnect(session, controller)
                val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(SessionCommand(STEP_LIVE_SENTENCE, Bundle.EMPTY))
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands)
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                if (customCommand.customAction != STEP_LIVE_SENTENCE || controller.uid != applicationInfo.uid) {
                    return super.onCustomCommand(session, controller, customCommand, args)
                }
                val active = stream.attachedTo(session.player)
                val direction = args.getInt("direction")
                val matches = args.getString("bookId") == stream.streamBookId &&
                    args.getInt("chapterIndex", -1) == stream.streamChapterPos
                if (active == null || !matches || (direction != -1 && direction != 1)) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                }
                active.stepSentence(direction)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        })
        .build()

    // A Service is a lifecycle owner (like a ViewModel), so owning this
    // scope is the structured-concurrency exception to the "no stored
    // scopes" rule: it is cancelled in onDestroy, completing the ownership.
    // The final progress save is launched with NonCancellable BEFORE that
    // cancel (see onDestroy), which detaches it from the scope's Job so
    // teardown cannot kill it.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null

    // A2: CPU stays awake across the gap between two streamed chapters.
    private val gapWakeLock: PowerManager.WakeLock by lazy {
        (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Auloud:streamgap")
            .apply { setReferenceCounted(false) }
    }
    private val streamGap = StreamGapLock(
        acquire = { gapWakeLock.acquire(it) },
        release = { if (gapWakeLock.isHeld) gapWakeLock.release() },
    )

    // Hand-built graph (no DI framework in Slice 1), mirroring MainActivity.
    // WP3/WP5 refinement: routing storage so books imported from SAF watch
    // folders (bundle paths are `<treeUri>|<rel>` tokens) read manifests and
    // resolve document-URI audio exactly like file-path books. No playback
    // logic changes: queue building, progress saves and controls are as-is.
    private val storage: BundleStorage by lazy {
        RoutingBundleStorage(FileBundleStorage()) { treeUri ->
            SafBundleStorage(treeUri, FrameworkSafBackend(contentResolver, treeUri))
        }
    }
    private val database: AuloudDatabase by lazy { AuloudDatabase.open(this) }
    private val libraryRepository: LibraryRepository by lazy {
        RoomLibraryRepository(database.bookDao(), storage)
    }
    private val progressRepository: ProgressRepository by lazy {
        RoomProgressRepository(database.progressDao())
    }

    private var currentBookId: String? = null
    /**
     * Book whose manifest, map and bundle are actually attached.
     * [currentBookId] changes when a load starts; this changes only after
     * the new prepare succeeds, so a jump cannot read the old book's text.
     */
    private var loadedBookId: String? = null
        // RD4: every set and clear (commit, failed load, abandon) reaches the UI.
        set(value) {
            field = value
            LoadedBookMonitor.set(value)
        }
    /**
     * RN8: chapter-to-media mapping for the loaded book (D-099 hook).
     * Identity for fully rendered books (saves pass through untouched);
     * sparse for partial books (media indexes convert to manifest chapter
     * positions on save, and the end of the rendered portion surfaces the
     * stop message instead of a finished save). Null while nothing is loaded.
     */
    private var currentMap: ChapterMediaMap? = null
    private var loadGeneration = 0
    private var chapterDurations: List<Long> = emptyList()
    private val preparer by lazy { BookPreparer(storage, libraryRepository, progressRepository) }
    private val systemEngines = StreamEnginePool { AndroidStreamTtsDriver(this) }
    private val streamBuilder by lazy {
        StreamChapterBuilder(
            storage = storage,
            voiceStore = { PrefsTtsStore.fromContext(this) },
            driverFactory = systemEngines::acquire,
            neuralFactory = { bookId, narrator, dialogue ->
                neuralStreamDriver(
                    scanAppModelPacks(this), narrator, dialogue,
                    speech = bookId?.let { BookSpeech(it, SpeechSessions.inDirectory(cacheDir)) }
                )
            },
        )
    }
    private val streamHost = object : StreamHost {
        override val currentBookId get() = this@PlaybackService.currentBookId
        override val loadedBookId get() = this@PlaybackService.loadedBookId
        override val manifest get() = currentManifest
        override val bundlePath get() = currentBundlePath
        override val loadGeneration get() = this@PlaybackService.loadGeneration
        override fun nextLoadGeneration() = ++this@PlaybackService.loadGeneration
        override val sessionPlayer get() = session?.player
        override fun renderedChapterPosOrZero(): Int {
            val media = session?.player?.currentMediaItemIndex ?: C.INDEX_UNSET
            return if (media == C.INDEX_UNSET) 0 else currentMap?.chapterPosOf(media) ?: 0
        }
        override fun playRenderedChapter(chapterPos: Int, startMs: Long) =
            this@PlaybackService.playRenderedChapter(chapterPos, startMs)
        override fun clearPendingStreamChapter() {
            pendingStreamChapter = null
        }
        override fun setSessionPlayer(player: Player) = this@PlaybackService.setSessionPlayer(player)
        override fun pauseRendered() {
            exoPlayer?.pause()
        }
        override fun attachRenderedPaused() {
            exoPlayer?.let { exo ->
                setSessionPlayer(exo)
                exo.pause()
            }
        }
        override fun loadBook(bookId: String) = this@PlaybackService.loadBook(bookId)
        override fun abandonLoadedBook() {
            clearLoadedBook()
            stopSelf()
        }
        override fun stopService() = stopSelf()
    }
    private val stream by lazy {
        StreamSession(
            scope = serviceScope,
            host = streamHost,
            saver = saver,
            streamGap = streamGap,
            buildChapter = { path, manifest, pos, sid ->
                // The reader can save new voices while rendered audio is still attached.
                val latest = BundleParser.parseFrom(storage, path.trimEnd('/') + "/manifest.json").getOrNull()
                if (latest == null || latest.id != manifest.id) {
                    refuseStream("stream unavailable (book changed)")
                } else {
                    streamBuilder.build(path, latest, pos, sid)
                }
            },
            voiceFactory = { driver, navigator, callbacks ->
                StreamVoice(this, driver, navigator, callbacks)
            },
            isRenderRunning = { path ->
                RenderStateStore.load(path, JavaFileRenderIo()).getOrNull()?.state == RenderJobState.RUNNING
            },
            sendRenderPause = { sendRenderAction(RenderService.ACTION_PAUSE, it) },
            sendRenderResume = { sendRenderAction(RenderService.ACTION_RESUME, it) },
            buildPdfPage = streamBuilder::buildPdf,
        )
    }
    private val recorder by lazy {
        ProgressRecorder(
            saver = saver,
            currentPlayer = { session?.player },
            saveStream = { player, reason -> stream.saveAttached(player, reason) },
            loadedBookId = { loadedBookId },
            currentMap = { currentMap },
            chapterDurations = { chapterDurations },
            advanceChapter = stream::advanceChapter,
        )
    }
    private val listener by lazy {
        RenderedPlayerListener(
            currentPlayer = { session?.player },
            recorder = recorder,
            advanceChapter = stream::advanceChapter,
        )
    }
    private val saver by lazy {
        ProgressSaver(
            scope = serviceScope,
            repository = progressRepository,
            uptimeMs = SystemClock::uptimeMillis,
            publishNotice = SkipNoticeMonitor::publish,
            onSaveStarted = { if (BuildConfig.DEBUG) DebugSaveTracker.recordSave(System.currentTimeMillis()) },
        )
    }
    /**
     * ST4: the rendered player, kept across session switches (the session
     * attaches exactly one player at a time; the other idles detached).
     */
    private var exoPlayer: ExoPlayer? = null
    /**
     * ST7-fix: chapter requested through the stream extra while its book
     * loads (fresh Tap-to-Listen races the async load; the jump branch
     * only runs when the book is already loaded). Consumed once by
     * [loadBook], cleared on every use.
     */
    private var pendingStreamChapter: ChapterPlayRequest? = null
    private var pendingRenderedItems: List<MediaItem> = emptyList()
    private var currentManifest: Manifest? = null
    private var currentBundlePath: String? = null
    /** RA8: sleep countdown (service-owned, survives UI closes). */
    private val sleep by lazy {
        SleepController(
            scope = serviceScope,
            currentPlayer = { session?.player },
            streamPosition = { p ->
                stream.attachedTo(p)?.let { StreamPosition(stream.streamChapterPos, stream.streamChapterSize) }
            },
            chapterDuration = { chapterDurations.getOrElse(it) { 0L } },
            saveNow = { recorder.saveNow(it) },
            uptimeMs = SystemClock::uptimeMillis,
        )
    }

    private val voicePreferences by lazy { getSharedPreferences(PrefsTtsStore.PREFS_NAME, MODE_PRIVATE) }
    private val voiceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (PrefsTtsStore.affectsLiveVoice(key) && stream.streamBookId != null) {
            val store = PrefsTtsStore.fromContext(this)
            val updated = currentManifest?.let { StreamSelection.read(it, store) }
                ?: if (stream.isPdfActive) StreamSelection.readGlobal(store) else null
            stream.invalidateVoices(updated)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
        val player = ExoPlayer.Builder(this, OpusRenderersFactory(this))
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        // Stop at the end of the book: never loop or shuffle chapters.
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.shuffleModeEnabled = false
        // Notification through Media3's default provider (play/pause,
        // previous, next derived from the playlist commands). No custom
        // notification code.
        // v3: notification-channel setup for API 26+ goes here; API 24 has
        // no channels and the default provider handles both.
        player.addListener(listener)
        exoPlayer = player
        session = buildSession(player)
        voicePreferences.registerOnSharedPreferenceChangeListener(voiceListener)
        saver.markSaved()
        // 5 s save cadence while playing. The loop itself allocates nothing
        // per tick; only an actual save launches a write coroutine.
        ticker = serviceScope.launch {
            while (isActive) {
                delay(ProgressSavePolicy.SAVE_INTERVAL_MS)
                val now = SystemClock.uptimeMillis()
                val current = session?.player ?: continue
                if (ProgressSavePolicy.shouldSavePeriodic(saver.lastSaveUptimeMs, now, current.isPlaying)) {
                    recorder.saveNow("periodic")
                }
            }
        }
    }

    // FU5: refuse untrusted apps here. The platform token (lock screen, Bluetooth) does not come through here, but the legacy placeholder (media buttons, legacy binds) does, and is allowed in allowController.
    override fun onGetSession(info: MediaSession.ControllerInfo): MediaSession? =
        session?.takeIf { allowController(info.packageName, packageName, info.isTrusted) }

    override fun onStartCommand(rawIntent: Intent?, flags: Int, startId: Int): Int {
        // C5: command extras count only from this app; media buttons carry none.
        val intent = rawIntent?.takeIf {
            PlaybackIntents.isTrustedToken(it.getStringExtra(PlaybackIntents.EXTRA_TOKEN))
        }
        // WP9: log EVERY start at entry -- a system restart after a
        // Samsung kill arrives with a null intent (or no book extra), which
        // is exactly the case this logging exists to diagnose. Branching
        // below is unchanged.
        Log.i(
            TAG,
            "onStartCommand action=${rawIntent?.action} trusted=${intent != null} " +
                "hasBookExtra=${intent?.hasExtra(PlaybackIntents.EXTRA_BOOK_ID)} " +
                "flags=$flags startId=$startId"
        )
        val bookId = intent?.getStringExtra(PlaybackIntents.EXTRA_BOOK_ID)?.takeIf { it.isNotBlank() }
        if (intent?.getBooleanExtra(PlaybackIntents.EXTRA_BUNDLE_UPDATED, false) == true) {
            if (bookId != null && bookId == currentBookId && bookId == loadedBookId) {
                saveDetachedPosition("bundle-updated")
                ++loadGeneration
                streamHost.attachRenderedPaused()
                stream.stopStreamPath(resumeRender = false)
                streamHost.abandonLoadedBook()
            }
            return super.onStartCommand(rawIntent, flags, startId)
        }
        // Opening another book must not leave its predecessor talking.
        if (intent?.getBooleanExtra(PlaybackIntents.EXTRA_STOP_STREAM_IF_OTHER, false) == true) {
            stream.stopStreamIfOtherBook(bookId)
            return super.onStartCommand(rawIntent, flags, startId)
        }
        // WP24 (PDF5): isolated on-demand preview speech via one-shot in-process token.
        val pdfToken = intent?.getStringExtra(PlaybackIntents.EXTRA_PDF_TOKEN)?.takeIf { it.isNotBlank() }
        if (pdfToken != null) {
            startPdfPreview(pdfToken)
            return super.onStartCommand(rawIntent, flags, startId)
        }
        if (bookId != null) {
            // Only user starts reset the gate; the automatic reload path does not come through here.
            stream.resetFailureGate()
            if (bookId != currentBookId) {
                Log.i(TAG, "onStartCommand loading bookId=$bookId")
                loadBook(bookId)
            } else {
                Log.i(TAG, "onStartCommand already loaded bookId=$bookId")
            }
        }
        // RA8: sleep timer command (independent of the book extra, so the
        // timer can be set/cancelled without touching playback).
        intent?.getStringExtra(PlaybackIntents.EXTRA_SLEEP_OPTION)?.let { sleep.applySleepOption(it) }
        // ST5: live chapter jump inside the loaded book (reader chapter
        // list while streaming); ST7-fix: a jump for a loading book is
        // stashed for loadBook (fresh Listen-now races the async load).
        if (intent?.hasExtra(PlaybackIntents.EXTRA_STREAM_CHAPTER) == true && bookId != null) {
            val requested = intent.getIntExtra(PlaybackIntents.EXTRA_STREAM_CHAPTER, -1)
            val sid = intent.getIntExtra(PlaybackIntents.EXTRA_SENTENCE_SID, -1).takeIf { it > 0 }
            val startMs = intent.getLongExtra(PlaybackIntents.EXTRA_SENTENCE_START_MS, -1L).takeIf { it >= 0 }
            if (bookId == currentBookId && requested >= 0) {
                if (sid == null && StreamRoute.resumesAttachedStream(
                        bookId = bookId,
                        requestedChapter = requested,
                        streamBookId = stream.streamBookId,
                        streamChapterPos = stream.streamChapterPos,
                        hasPlayer = stream.streamPlayer != null
                    )
                ) {
                    // ST7-fix: the same chapter is already attached (paused
                    // or playing). Resume it; restarting would send the
                    // listener back to sentence 1 after every pause.
                    stream.streamPlayer?.play()
                } else {
                    pendingStreamChapter = ChapterPlayRequest(requested, sid, startMs)
                    // Only a loaded book can jump; a loading book consumes
                    // the stashed chapter after its prepare swaps the text.
                    if (bookId == loadedBookId) {
                        stream.jumpStreamToChapter(requested, sid, startMs)
                    }
                }
            }
        }
        return super.onStartCommand(rawIntent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved")
        recorder.saveNow("task-removed")
        super.onTaskRemoved(rootIntent)
    }

    private fun saveDetachedPosition(reason: String) {
        // Capture synchronously while the players are still alive. RN8:
        // the playlist index converts to a manifest chapter position, so
        // a sparse book never saves the wrong chapter (unmapped skips).
        // ST4: the stream path saves its sentence sid instead (position 0
        // plus the IN1 column); exactly one path is attached.
        val player = session?.player
        val streamSave = stream.attachedSaveOrNull(player)
        val finalPoint = destroySavePointOrNull(
            loadedBookId ?: currentBookId,
            player?.currentMediaItemIndex ?: C.INDEX_UNSET,
            (player?.currentPosition ?: 0L).coerceAtLeast(0L),
            currentMap
        )
        if (streamSave != null) {
            saver.launch(
                ProgressSavePolicy.SavePoint(streamSave.bookId, streamSave.chapterPos, 0L),
                reason,
                NonCancellable,
                sentenceSid = streamSave.sid
            )
        } else if (finalPoint != null) {
            // Launch before the scope cancel with NonCancellable: this
            // detaches the write from the scope's Job, so cancel() below
            // cannot kill it. Residual window: if the process itself is
            // killed mid-write the save is lost; the 5 s cadence bounds
            // that loss. Inherent to process kill, accepted for Slice 1.
            saver.launch(finalPoint, reason, NonCancellable)
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        voicePreferences.unregisterOnSharedPreferenceChangeListener(voiceListener)
        ticker?.cancel()
        ticker = null
        saveDetachedPosition("destroy")
        val player = session?.player
        // Complete scope ownership, then release per the Slice 1 plan.
        // ST4: the session's player plus whichever path idles detached.
        // A stream-paused render job stays paused here (its notification
        // resumes it); destroy never auto-resumes render work (D-134).
        serviceScope.cancel()
        stream.endGapAndReleaseDeferred()
        session?.release()
        session = null
        try {
            player?.release()
        } catch (e: Exception) {
            Log.w(TAG, "player release: ${e.message}")
        }
        try {
            exoPlayer?.takeIf { it !== player }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "exo release: ${e.message}")
        }
        stream.releaseDetached(player)
        systemEngines.close()
        exoPlayer = null
        // Clear after the players stop: a sid callback in flight during
        // teardown must not republish the book this service just left.
        StreamSidMonitor.clear()
        LoadedBookMonitor.clear()
        super.onDestroy()
    }

    /** Loads [bookId] from storage and prepares it paused at the saved spot. */
    private fun loadBook(bookId: String) {
        if (session?.player == null) return
        val opened = StreamSidMonitor.openedBookId
        if (opened != null && opened != bookId) {
            Log.i(TAG, "load skipped for book=$bookId; reader on $opened")
            return
        }
        // The service's book boundary is here, not only in the UI: a
        // different book's stream must not keep playing during this load.
        stream.stopStreamIfOtherBook(bookId)
        // Persist the outgoing book before its identity changes. Rendered
        // saves key on loadedBookId (still the old book here), so this
        // writes the old spot under the old book, never the new one.
        if (loadedBookId != null && loadedBookId != bookId) {
            recorder.saveNow("book-switch")
        }
        // The new load owns any pending chapter jump; until its prepare
        // succeeds the attached manifest is still the previous book's.
        pendingStreamChapter = null
        pendingRenderedItems = emptyList()
        val generation = ++loadGeneration
        currentBookId = bookId
        serviceScope.launch {
            val prepareStart = SystemClock.elapsedRealtime()
            val prepared = try {
                withContext(Dispatchers.IO) { preparer.prepare(bookId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "loadBook: $bookId failed: ${e.message}")
                null
            }
            debugLog(TAG) { "prepare done ok=${prepared != null} in ${SystemClock.elapsedRealtime() - prepareStart}ms" }
            // A newer request superseded this one; leave the newer load alone.
            if (generation != loadGeneration) return@launch
            val player = session?.player ?: return@launch
            if (prepared == null) {
                currentBookId = null
                loadedBookId = null
                pendingStreamChapter = null
                currentMap = null
                currentManifest = null
                currentBundlePath = null
                stopSelf()
                return@launch
            }
            val count = prepared.manifest.chapters.size
            val requested = pendingStreamChapter?.takeIf { it.chapterPos in 0 until count }
            pendingStreamChapter = null
            val savedPos = prepared.savedChapter
            // ST4: stream-only books (no playable audio) start on the
            // stream path when the gate allows it.
            if (prepared.mediaItems.isEmpty()) {
                commitLoadedBook(bookId, prepared)
                val pos = requested?.chapterPos ?: savedPos?.coerceIn(0, (count - 1).coerceAtLeast(0)) ?: 0
                val sid = if (requested == null) prepared.savedSid else requested.streamSid(savedPos, prepared.savedSid)
                stream.startStreamChapter(bookId, pos, sid, generation, stopOnRefusal = true)
                return@launch
            }
            // ST4: a saved unrendered chapter streams instead of falling
            // back to the first rendered item. ST7-fix: a requested
            // chapter (fresh Listen-now) wins over the saved one.
            val streamPos = requested?.chapterPos ?: savedPos
            if (streamPos != null &&
                !isRenderedAt(prepared.manifest, streamPos)
            ) {
                pendingRenderedItems = prepared.mediaItems
                commitLoadedBook(bookId, prepared)
                val sid = if (requested == null) prepared.savedSid else requested.streamSid(savedPos, prepared.savedSid)
                stream.startStreamChapter(bookId, streamPos, sid, generation, stopOnRefusal = true)
                return@launch
            }
            // A render paused for another book's stream stays paused (its
            // notification resumes it); same-book handoffs resume it.
            stream.stopStreamPath(resumeRender = stream.streamBookId == null || stream.streamBookId == bookId)
            val exo = exoPlayer ?: player
            val target = requested?.renderedStart(prepared.map)
            val start = target ?: prepared.start
            setSessionPlayer(exo)
            exo.setMediaItems(
                prepared.mediaItems,
                start.chapterIndex,
                start.positionMs
            )
            // Commit identity only now that the player holds the new book:
            // a progress callback between the media swap and this line still
            // maps to the old book, never the new one.
            commitLoadedBook(bookId, prepared)
            exo.prepare()
            exo.playWhenReady = target != null
            if (target == null) saver.markSaved() else recorder.saveNow("find-in-book")
            Log.i(
                TAG,
                "loadBook: $bookId chapters=${prepared.mediaItems.size} " +
                    "start=${start.chapterIndex}@${start.positionMs}"
            )
        }
    }

    private fun startPdfPreview(token: String) {
        val request = PdfSpeechBridge.take(token) ?: return
        if (loadedBookId != null) {
            recorder.saveNow("book-switch")
        }
        clearLoadedBook()
        stream.resetFailureGate()
        stream.startPdfSpeech(request, loadGeneration)
    }

    private fun clearLoadedBook() {
        ++loadGeneration
        currentBookId = null
        loadedBookId = null
        pendingStreamChapter = null
        currentMap = null
        currentManifest = null
        currentBundlePath = null
        chapterDurations = emptyList()
        pendingRenderedItems = emptyList()
        exoPlayer?.pause()
        exoPlayer?.clearMediaItems()
    }

    /**
     * Publishes the loaded-book identity ([loadedBookId] plus the map,
     * manifest and durations that belong with it). Called only once the
     * player holds this book's media (or the stream owns it), so a progress
     * save can never pair the new book id with the previous book's position.
     */
    private fun commitLoadedBook(bookId: String, prepared: PreparedBook) {
        chapterDurations = prepared.durations
        currentMap = prepared.map
        currentManifest = prepared.manifest
        currentBundlePath = prepared.bundlePath
        loadedBookId = bookId
    }

    /**
     * Swap the session's player in place (exactly one audible path).
     * Rebuilding the session would disconnect the reader's controller, so
     * live sids and seeks stop reaching the UI even though audio continues.
     */
    private fun setSessionPlayer(player: Player) {
        val current = session
        if (current == null) {
            session = buildSession(player)
            applyPersistedSpeed(player)
            return
        }
        try {
            current.setPlayer(player)
        } catch (e: Exception) {
            Log.w(TAG, "session setPlayer: ${e.message}; rebuilding")
            current.release()
            session = buildSession(player)
        }
        applyPersistedSpeed(player)
    }

    /** A new Exo starts at 1x; the pref must survive every session swap. */
    private fun applyPersistedSpeed(player: Player) {
        try {
            player.setPlaybackParameters(
                PlaybackParameters(
                    PrefsReaderModeStore.fromContext(this).playbackSpeed(),
                    1.0f
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "apply speed: ${e.message}")
        }
    }

    private fun sendRenderAction(action: String, bookId: String?) {
        if (bookId == null) return
        try {
            startService(
                Intent(this, RenderService::class.java)
                    .setAction(action)
                    .putExtra(RenderService.EXTRA_BOOK_ID, bookId)
            )
        } catch (e: Exception) {
            Log.w(TAG, "render action $action: ${e.message}")
        }
    }

    /** Seek the rendered path at a manifest chapter (false when unmapped). */
    private fun playRenderedChapter(chapterPos: Int, startMs: Long): Boolean {
        val media = currentMap?.mediaIndexOf(chapterPos) ?: return false
        val exo = exoPlayer ?: return false
        setSessionPlayer(exo)
        if (pendingRenderedItems.isEmpty()) {
            exo.seekTo(media, startMs)
        } else {
            exo.setMediaItems(pendingRenderedItems, media, startMs)
            pendingRenderedItems = emptyList()
        }
        exo.prepare()
        exo.play()
        return true
    }

    companion object {
        /** ST4: engine-failure notice (saves stand, rendered audio untouched). */
        const val STREAM_FAILED_MESSAGE = "live voice failed"

        /**
         * FP2: consecutive progress writes failed (stuck store: full disk,
         * dead SD). Playback continues; the position is at risk until a
         * write lands.
         */
        const val SAVE_FAILED_MESSAGE = "Progress not saving - storage unavailable"

        /** FP1: End-of-chapter sleep refusal on the stream path. */
        const val SLEEP_END_OF_CHAPTER_ON_STREAM =
            "End-of-chapter sleep needs rendered audio."

        private const val TAG = "AuloudPlayback"
    }
}

/**
 * RN8: destroy-path save point (JVM-testable half of `PlaybackService.onDestroy`).
 *
 * Converts the playlist [mediaIndex] to a manifest chapter position through
 * [RenderServicePolicy.chapterPosForMedia] and builds the save point, exactly
 * mirroring `saveProgressNow`. Returns null when unmapped (skip the save
 * instead of writing the wrong chapter) or when there is nothing loaded.
 * Null [map] passes through (service not loaded yet); identity maps pass
 * through untouched, so rendered books behave exactly as before.
 */
internal fun destroySavePointOrNull(
    bookId: String?,
    mediaIndex: Int,
    positionMs: Long,
    map: ChapterMediaMap?
): ProgressSavePolicy.SavePoint? {
    val chapterPos = RenderServicePolicy.chapterPosForMedia(mediaIndex, map) ?: return null
    return ProgressSavePolicy.pointOrNull(bookId, chapterPos, positionMs.coerceAtLeast(0L))
}
