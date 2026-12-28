package app.auloud.player.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.Manifest
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.data.ProgressEntity
import app.auloud.player.data.ProgressRepository
import app.auloud.player.ingest.IngestPipeline
import app.auloud.player.ingest.StrayTempSweep
import app.auloud.player.ingest.StaleImportSweep
import app.auloud.player.reader.ReaderMode
import app.auloud.player.reader.isListenAvailable
import app.auloud.player.reader.shownMode
import app.auloud.player.render.RenderJobProgress
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.WatchFolder
import app.auloud.player.storage.WatchFolderStore
import app.auloud.player.storage.WatchFolders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * WP5: one row of the library list.
 *
 * [progressFraction] is a Slice 1 approximation: the saved chapter position
 * over the book's total duration, clamped to 0..1 (the ViewModel does not
 * read chapter tables, only [BookEntity.durationMs]). WP7 shows exact
 * chapter progress. Null for a stream-only save (see [progressFraction]):
 * the row shows no bar.
 */
data class BookUiModel(
    val id: String,
    val title: String,
    val author: String?,
    /**
     * Resolved cover reference, or null when the bundle has no readable cover.
     * File books carry the file path; SAF books carry the `content://`
     * document URI resolved at import via `BundleStorage.coverUri` — both
     * load through Coil with placeholder fallback.
     */
    val coverPath: String?,
    val durationMs: Long,
    val progressFraction: Float?,
    val isMissing: Boolean,
    /**
     * RA7: bundle directory token for this book (file path or SAF
     * `<tree>|<rel>` token, as listed). The reader resolves chapter text
     * paths against it; never displayed (labels come from [WatchFolders]).
     */
    val bundleDir: String,
    /**
     * IN8: manifest `render_state` (`none`, `partial`, `complete`, null
     * for 1.x books), as last seen by a rescan. The library chip derives
     * from it plus [renderJob] via `renderChipText` (job first, then
     * render_state); null means rendered legacy.
     */
    val renderState: String? = null,
    /**
     * RN9: render job progress for this book (the job file as last seen
     * by a rescan; null when no job file was read). The library chip
     * prefers it over [renderState] (see `renderChipText`).
     */
    val renderJob: RenderJobProgress? = null,
    /**
     * VS5: chapters whose audio no longer matches the book voices (0
     * when unknown or none stale). The library shows the stale chip next
     * to the render chip (see `staleChipText`); tap opens the book like
     * the RN9 chip.
     */
    val staleChapters: Int = 0,
    /** WP26 (PDF7 #90): persistent favorite flag keyed by stable book ID. */
    val isFavorite: Boolean = false,
    /** Epoch millis of the saved progress row, or null when the book has no saved progress. */
    val lastOpenedAt: Long? = null,
    /** 0-based chapter index of the saved progress row, or null when unopened. */
    val progressChapterIndex: Int? = null,
    /** 1-based streaming sentence sid when saved without timed milliseconds. */
    val progressSentenceSid: Int? = null,
    /** Saved playback position in milliseconds, or null when unopened. */
    val progressPositionMs: Long? = null,
    val pdfCoverSource: String? = null
)

/**
 * WP5: a bundle folder that was skipped during rescan. [bundleDir] is a
 * DISPLAY label (file paths pass through; SAF `<tree>|<rel>` tokens collapse
 * to their bundle rel, e.g. `my-book`) — raw tokens never reach the UI.
 * [reason] always names the file and the rule broken (WP2 validation message
 * format, e.g. `manifest.json: chapter 1 audio file missing audio/ch001.mp3`).
 */
data class ImportError(val bundleDir: String, val reason: String)

/** WP5 library screen state. */
data class LibraryUiState(
    val hasPermission: Boolean = false,
    val isScanning: Boolean = false,
    /** True until the first books emission and the first scan have settled; the empty state waits for it. */
    val isLoading: Boolean = false,
    val books: List<BookUiModel> = emptyList(),
    val errors: List<ImportError> = emptyList(),
    val continueBook: ContinueBook? = null,
    val filter: LibraryFilter = LibraryFilter.All,
    val favoriteBookIds: Set<String> = emptySet(),
    val visibleBooks: List<BookUiModel> = filterLibraryBooks(books, filter, favoriteBookIds)
)

data class ContinueBook(val book: BookUiModel, val chapterIndex: Int, val sentenceSid: Int?) {
    internal fun mode(savedMode: ReaderMode): ReaderMode = when {
        isListenAvailable(book.renderState) -> shownMode(savedMode)
        book.renderState == "partial" && sentenceSid == null -> ReaderMode.Listen
        savedMode == ReaderMode.ReadListen -> ReaderMode.ReadListen
        else -> ReaderMode.Read
    }
}

/**
 * WP5: scans the watch folders and exposes imported books. WP3/WP5
 * refinement: rescan covers EVERY entry of [WatchFolderStore] (file-path
 * folders via `FileBundleStorage`, tree-URI folders via `SafBundleStorage`,
 * both behind the single [BundleStorage] routing delegate) and aggregates
 * books plus skipped-with-reason errors across folders.
 *
 * Depends on WP3 ([BundleStorage], [WatchFolderStore]) and WP4
 * ([LibraryRepository], [ProgressRepository]) as-is. The ViewModel performs
 * no file I/O itself and never touches `java.io.File`: manifest text comes
 * from [BundleStorage.readText], parsing from WP2 [BundleParser] (`parseText`
 * seam, so SAF document text uses the same rules with no duplication), and
 * validation from WP2 [BundleValidator] with the existence-check seam wired
 * to [BundleStorage.exists] — one rule implementation, so the messages can
 * never drift from WP2.
 *
 * API 24 safe: string path joins, no `java.time`. (No `android.util.Log`
 * here on purpose: the ViewModel stays plain-JVM-testable; lifecycle and
 * progress events are logged by the activity/service layers.)
 */
class LibraryViewModel(
    private val storage: BundleStorage,
    private val watchFolderStore: WatchFolderStore,
    private val libraryRepository: LibraryRepository,
    private val progressRepository: ProgressRepository,
    private val isPermissionGranted: () -> Boolean,
    private val requestPermission: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    externalScope: CoroutineScope? = null,
    /**
     * RN9: reads the render job for a bundle dir (the `render-job.json`
     * the render service writes), or null when there is none. Best
     * effort and never throwing (a throw reads as no job); production
     * wires the file reader, tests inject a fake. Defaults to null so
     * the chip falls back to the `render_state` map exactly as before.
     */
    private val renderJobReader: ((bundleDir: String) -> RenderJobProgress?) = { null },
    /**
     * VS5: counts stale chapters for an imported book (parsed manifest
     * plus bundle dir), or null when unknown (read-only book, nothing
     * rendered, unreadable). Best effort and never throwing (a throw or
     * null reads as no chip); production scans through `StaleBookScan`
     * (rendered chapter texts stream one at a time), tests inject a
     * fake. Defaults to null so rows render exactly as before.
     */
    private val staleReader: ((manifest: Manifest, bundleDir: String) -> Int?)? = null,
    /**
     * Manifest mtimes of books that already passed full validation; a
     * matching mtime skips the per-chapter text check on rescan. Null
     * validates every book every time (the old behavior).
     */
    private val validationStamps: ValidationStamps? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * WP26 (PDF7 #90): persistent favorite store keyed by stable book ID.
     * Defaults to an in-memory store so existing callers and JVM tests stay
     * source-compatible; production wires [PrefsLibraryFavoritesStore].
     */
    private val favoritesStore: LibraryFavoritesStore = InMemoryLibraryFavoritesStore()
) : ViewModel() {

    // `viewModelScope` is only touched when no test scope is supplied, so
    // plain-JVM unit tests never need `Dispatchers.Main`.
    private val scope: CoroutineScope by lazy { externalScope ?: viewModelScope }

    // Null until Room's first emission, so "not loaded" differs from "no books".
    private val books: StateFlow<List<BookEntity>?> by lazy {
        libraryRepository.books().stateIn(scope, SharingStarted.Eagerly, null)
    }
    // Set once the first scan finished (or was skipped for lack of permission).
    private val scanSettled = MutableStateFlow(false)
    // Scan failures (rewritten by every rescan) plus host notices (folder
    // grants lost, /Auloud creation failed, picker problems) that must
    // survive rescans. Split so a rescan can never wipe a notice; the UI
    // sees notices first, then scan failures.
    private val scanErrors = MutableStateFlow<List<ImportError>>(emptyList())
    private val notices = MutableStateFlow<List<ImportError>>(emptyList())
    // IN8: manifest render_state by book id, as last seen by a rescan
    // (replaced wholesale by every rescan). Drives the "Not rendered"
    // chip; books never scanned show no chip.
    private val renderStates = MutableStateFlow<Map<String, ScannedBook>>(emptyMap())
    // RN9: render job progress by book id, same wholesale refresh (a
    // finished render plus rescan moves the chip from "Rendering N%" to
    // the render_state chip with no extra invalidation).
    private val renderJobs = MutableStateFlow<Map<String, RenderJobProgress>>(emptyMap())
    // VS5: stale chapter counts by book id, same wholesale refresh (a
    // voice change plus rescan moves the chip from nothing to "N
    // chapters need re-render" with no extra invalidation).
    private val staleCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val isScanning = MutableStateFlow(false)
    private val favoriteIds = MutableStateFlow(favoritesStore.favoriteIds())
    private val selectedFilter = MutableStateFlow(LibraryFilter.All)
    /**
     * FP2: owns the whole rescan. The `isScanning` flag check in [rescan]
     * races a second call (the first launch may not run before it), so a
     * rapid second rescan must also fail here via [Mutex.tryLock].
     */
    private val scanMutex = Mutex()
    private val hasPermission = MutableStateFlow(false)

    val uiState: StateFlow<LibraryUiState> by lazy {
        val errorsAll = combine(notices, scanErrors) { noticeList, scanList ->
            noticeList + scanList
        }
        // RN9: states plus jobs pair first (the 4-flow combine below
        // keeps typed params; a 5-flow combine would drop to Any?).
        // VS5: stale counts ride the same pair (a typed Triple keeps the
        // combine readable).
        val renderPart = combine(renderStates, renderJobs, staleCounts) { states, jobs, stale ->
            RenderPart(states, jobs, stale)
        }
        val positions = progressRepository.observeAll()
            .onStart { emit(emptyMap()) }
            .catch { error ->
                if (error !is Exception || error is CancellationException) throw error
                emit(emptyMap())
            }
        val booksPart = combine(books, positions, errorsAll, renderPart) { bookList, saved, errorList, render ->
            val (states, jobs, stale) = render
            BooksPart(bookList, saved, errorList, states, jobs, stale)
        }
        val viewPart = combine(favoriteIds, selectedFilter) { favorites, filter ->
            favorites to filter
        }
        val flagsPart = combine(isScanning, hasPermission, scanSettled, viewPart) {
            scanning, permission, settled, (favorites, filter) ->
            FlagsPart(scanning, permission, settled, favorites, filter)
        }
        combine(booksPart, flagsPart) { left, right ->
            val (bookList, positions, errorList, states, jobs, stale) = left
            val (scanning, permission, settled, favorites, filter) = right
            val loaded = bookList != null
            val rows = bookList.orEmpty().map { book ->
                val position = positions[book.id]
                BookUiModel(
                    id = book.id,
                    title = book.title,
                    author = book.author,
                    coverPath = book.coverPath,
                    durationMs = book.durationMs,
                    progressFraction = progressFraction(book.durationMs, position),
                    isMissing = book.isMissing,
                    bundleDir = book.bundlePath,
                    renderState = states[book.id]?.renderState,
                    pdfCoverSource = states[book.id]?.takeIf { it.dir == book.bundlePath }?.pdfSource,
                    renderJob = jobs[book.id],
                    staleChapters = stale[book.id] ?: 0,
                    isFavorite = book.id in favorites,
                    lastOpenedAt = position?.updatedAt,
                    progressChapterIndex = position?.chapterIndex,
                    progressSentenceSid = position?.sentenceSid,
                    progressPositionMs = position?.positionMs
                )
            }
            val recent = rows.asSequence()
                .filterNot { it.isMissing }
                .mapNotNull { book -> positions[book.id]?.let { book to it } }
                .maxByOrNull { (_, position) -> position.updatedAt }
                ?.let { (book, position) -> ContinueBook(book, position.chapterIndex, position.sentenceSid) }
            LibraryUiState(
                hasPermission = permission,
                isScanning = scanning,
                isLoading = !loaded || (bookList.isNullOrEmpty() && !settled),
                books = rows,
                errors = errorList,
                continueBook = recent,
                filter = filter,
                favoriteBookIds = favorites,
                visibleBooks = filterLibraryBooks(rows, filter)
            )
        }.stateIn(
            scope, SharingStarted.Eagerly,
            LibraryUiState(
                hasPermission = hasPermission.value,
                isLoading = true,
                filter = selectedFilter.value,
                favoriteBookIds = favoriteIds.value
            )
        )
    }

    init {
        hasPermission.value = isPermissionGranted()
        // Touch the lazy flows so collection starts even before the UI
        // subscribes (unit tests read `uiState` only after acting).
        @Suppress("UNUSED_EXPRESSION")
        uiState
        if (hasPermission.value) {
            rescan(sweepStaleImports = true)
        } else {
            scanSettled.value = true
        }
    }

    /** Re-scans ALL watch folders: imports valid bundles, records per-bundle errors. Never throws. */
    fun rescan(sweepStaleImports: Boolean = false) {
        if (isScanning.value) return
        if (!isPermissionGranted()) {
            hasPermission.value = false
            scanSettled.value = true
            return
        }
        hasPermission.value = true
        scope.launch(ioDispatcher) {
            // FP2: the flag check above races a second call, so the mutex
            // owns the whole scan; a rapid second rescan finds it held and
            // returns without touching the library.
            if (!scanMutex.tryLock()) return@launch
            try {
                isScanning.value = true
                val folders = try {
                    watchFolderStore.getWatchFolders()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    scanErrors.value = listOf(
                        err(
                            "Book folders",
                            "watch folders: cannot read folder list: ${e.message}"
                        )
                    )
                    return@launch
                }
                val failures = mutableListOf<ImportError>()
                val allDirs = mutableListOf<String>()
                val states = mutableMapOf<String, ScannedBook>()
                val jobs = mutableMapOf<String, RenderJobProgress>()
                val stale = mutableMapOf<String, Int>()
                for (folder in folders) {
                    val root = WatchFolders.rootString(folder)
                    // User-visible folder label: decoded display name, never
                    // a raw tree URI.
                    val folderLabel = WatchFolders.displayName(folder)
                    // Staged imports (fast open): at startup only, drop
                    // books still marked importing (their process died;
                    // no import can be running yet). Manual rescans never
                    // sweep: a live import's book must survive.
                    if (sweepStaleImports) {
                        // IN8: sweep stray import temps (a killed import's
                        // `.tmp-<id>` folder carries a manifest, so without this
                        // the listing below would read it as a book). Startup
                        // only: a manual rescan must not delete a live import's temp.
                        try {
                            StrayTempSweep.sweep(root, storage)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        try {
                            StaleImportSweep.sweep(root, storage)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                    val dirs = try {
                        storage.listBundleDirs(root)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures += err(
                            folderLabel,
                            "$folderLabel: cannot list books folder: ${e.message}"
                        )
                        continue
                    }
                    for (dir in dirs) {
                        // IN8: never read an import temp as a book (a temp
                        // born from a concurrent import after the sweep).
                        if (StrayTempSweep.isStrayDir(dir)) continue
                        // Staged imports (fast open): a marked dir is still
                        // arriving; skip it quietly (no validation, no
                        // import, no error). Stale markers die at startup
                        // (see the sweep below), so a skip here always
                        // means a live import in this process.
                        val importing = try {
                            storage.exists(join(dir, IngestPipeline.IMPORTING_FILENAME))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                        if (importing) continue
                        // Bundle label: SAF tokens collapse to the bundle
                        // name; file paths pass through.
                        val dirLabel = WatchFolders.displayPath(dir)
                        try {
                            // Mtime first: a write landing after this read leaves a
                            // newer mtime than the stamp, never an older one.
                            val manifestMtime = manifestMtimeOf(dir)
                            val manifest = BundleParser.parseFrom(storage, join(dir, MANIFEST_FILE))
                                .getOrElse { throw it }
                            // CP4: text-file check runs through the SAME
                            // validator rules via the storage seams
                            // (`exists` + `readText`); huge/missing/invalid
                            // chapter text becomes chapter-scoped errors.
                            val unchanged = manifestMtime != null &&
                                validationStamps?.get(dir) == manifestMtime
                            // Keep cheap existence checks on rescans. Only new or changed
                            // manifests need chapter parsing and streamed integrity checks.
                            val chapterReader: ((String) -> String?)? =
                                if (unchanged) null else storage::readText
                            val problems = BundleValidator.validate(
                                dir, manifest, storage::exists, chapterReader, storage::sizeBytes,
                                hashSource = !unchanged && manifest.specVersion == "1.3",
                                openInput = storage::openInput,
                                probeAudio = !unchanged
                            )
                            if (problems.isEmpty() && !unchanged) stampIfSettled(dir, manifestMtime)
                            val (chapterProblems, manifestProblems) = problems.partition(::isChapterFileProblem)
                            if (manifestProblems.isNotEmpty()) {
                                failures += err(dirLabel, problems.joinToString("; "))
                                continue
                            }
                            if (chapterProblems.isNotEmpty()) {
                                val badIndexes = chapterProblems.mapNotNull {
                                    CHAPTER_RE.find(it)?.groupValues?.get(1)?.toIntOrNull()
                                }.toSet()
                                if (manifest.chapters.all { it.index in badIndexes }) {
                                    failures += err(dirLabel, problems.joinToString("; "))
                                    continue
                                }
                            }
                            val imported = libraryRepository.importBundle(dir, manifest)
                            if (imported.isFailure) {
                                val reason = imported.exceptionOrNull()?.message
                                    ?: "$dirLabel: manifest.json: import failed"
                                failures += err(dirLabel, reason)
                                continue
                            }
                            val pdf = manifest.source?.file?.takeIf { manifest.type == "pdf" }
                                ?.let { BundleValidator.safeJoin(dir, it) }
                            states[manifest.id] = ScannedBook(dir, manifest.renderState, pdf)
                            try {
                                renderJobReader(dir)?.let { jobs[manifest.id] = it }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                            stale[manifest.id] = try {
                                staleReader?.invoke(manifest, dir) ?: 0
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                0
                            }
                            // Combine audio and text problems into one notice per chapter.
                            val byChapter = chapterProblems.groupBy {
                                CHAPTER_RE.find(it)?.groupValues?.get(1) ?: it
                            }
                            for (group in byChapter.values) {
                                failures += err(dirLabel, group.joinToString("; "))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failures += err(
                                dirLabel,
                                e.message ?: "$dirLabel: manifest.json: import failed"
                            )
                        }
                    }
                    allDirs += dirs
                }
                try {
                    val missing = libraryRepository.refreshMissing(allDirs)
                    if (missing.isFailure) {
                        failures += err(
                            "Book folders",
                            missing.exceptionOrNull()?.message
                                ?: "could not refresh missing books"
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += err(
                        "Book folders",
                        e.message ?: "could not refresh missing books"
                    )
                }
                scanErrors.value = failures
                renderStates.value = states
                renderJobs.value = jobs
                staleCounts.value = stale
            } finally {
                isScanning.value = false
                scanSettled.value = true
                scanMutex.unlock()
            }
        }
    }

    /**
     * IN8: library delete (row action, confirmed in the dialog): the
     * repository removes the book folder, then the row plus the saved
     * position in one Room transaction. Failures surface as library
     * notices (never silent, never a crash); the books flow refreshes
     * the list on success with no rescan needed.
     */
    fun deleteBook(bookId: String) {
        scope.launch(ioDispatcher) {
            val deleted = try {
                libraryRepository.deleteBook(bookId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (deleted.isFailure) {
                addNotice(
                    "Library",
                    deleted.exceptionOrNull()?.message ?: "$bookId: could not delete book"
                )
            } else {
                favoriteIds.value = favoritesStore.setFavorite(bookId, false)
            }
        }
    }

    /** Switches the active library collection view (All, Recent, or Favorites). */
    fun selectFilter(filter: LibraryFilter) {
        selectedFilter.value = filter
    }

    /** Toggles the persistent favorite state for a stable manifest [bookId]. */
    fun toggleFavorite(bookId: String) {
        if (bookId.isBlank()) return
        favoriteIds.value = favoritesStore.toggleFavorite(bookId)
    }

    /** Sets the persistent favorite state for a stable manifest [bookId]. */
    fun setFavorite(bookId: String, favorite: Boolean) {
        if (bookId.isBlank()) return
        favoriteIds.value = favoritesStore.setFavorite(bookId, favorite)
    }

    /** Re-reads favorites from [favoritesStore] in case another surface updated prefs. */
    fun refreshFavorites() {
        favoriteIds.value = favoritesStore.favoriteIds()
    }

    /** Retry button in the no-permission state: re-runs the WP3 runtime prompt. */
    fun onRetryPermission() {
        requestPermission()
    }

    /** Called by the host activity with the WP3 permission launcher result. */
    fun onPermissionResult(granted: Boolean) {
        hasPermission.value = granted
        if (granted) {
            rescan()
        }
    }

    /**
     * Host-driven notice (lost folder grant, `/Auloud` creation failure,
     * picker problems): shown in the library error list ahead of scan
     * failures and kept across rescans. Exact duplicates are ignored.
     * Plain state op — safe from any thread, unit-tested on plain JVM.
     */
    fun addNotice(dir: String, reason: String) {
        val notice = err(dir, reason)
        if (notices.value.none { it == notice }) {
            notices.value = notices.value + notice
        }
    }

    /**
     * A finished in-app import already self-validated the book, so stamp it:
     * the rescan that follows skips its text check instead of re-reading it.
     */
    fun markValidated(bundleDir: String) {
        if (validationStamps == null) return
        scope.launch(ioDispatcher) { stampIfSettled(bundleDir, manifestMtimeOf(bundleDir)) }
    }

    /** A manifest still being written (mtime within the age floor) is never stamped. */
    private fun stampIfSettled(dir: String, mtime: Long?) {
        if (mtime != null && clock() - mtime >= STAMP_MIN_AGE_MS) validationStamps?.put(dir, mtime)
    }

    private fun manifestMtimeOf(dir: String): Long? = try {
        storage.lastModified(join(dir, MANIFEST_FILE))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun join(dir: String, rel: String): String =
        dir.trimEnd('/') + '/' + rel.trimStart('/')

    /**
     * Builds a UI-safe [ImportError]: dir and reason pass through
     * [WatchFolders.sanitizeUiText] so embedded SAF tokens (e.g. inside
     * storage exception messages) collapse to bundle names/labels.
     */
    private fun err(dir: String, reason: String): ImportError =
        ImportError(WatchFolders.sanitizeUiText(dir), WatchFolders.sanitizeUiText(reason))

    companion object {
        private const val MANIFEST_FILE = "manifest.json"

        /** Coarse filesystem mtimes: a manifest younger than this may still change unseen. */
        private const val STAMP_MIN_AGE_MS = 2_000L
        private val CHAPTER_RE = Regex("chapter (\\d+)")
    }
}

/**
 * IN8: rescan snapshot for the library rows (books, saved positions,
 * scan failures, render states, render jobs, stale counts).
 * Destructured once in the uiState combine; a tiny holder keeps the
 * combine readable.
 */
private data class BooksPart(
    val books: List<BookEntity>?,
    val positions: Map<String, ProgressEntity>,
    val errors: List<ImportError>,
    val renderStates: Map<String, ScannedBook>,
    val renderJobs: Map<String, RenderJobProgress>,
    val staleCounts: Map<String, Int>
)

/**
 * VS5: render-state half of the rescan snapshot (states, jobs, stale
 * counts). A typed Triple keeps the outer combine readable (a 5-flow
 * combine would drop to Any?).
 */
private data class RenderPart(
    val states: Map<String, ScannedBook>,
    val jobs: Map<String, RenderJobProgress>,
    val stale: Map<String, Int>
)

private data class ScannedBook(val dir: String, val renderState: String?, val pdfSource: String?)

private data class FlagsPart(
    val isScanning: Boolean,
    val hasPermission: Boolean,
    val scanSettled: Boolean,
    val favorites: Set<String>,
    val filter: LibraryFilter
)

/**
 * CP4: chapter-scoped file problems (bad audio/text file for some chapters)
 * that allow a partial import when the manifest itself is valid. Everything
 * else (unparsable manifest, no chapters, missing required fields, bad
 * durations) is manifest-level and still blocks the import.
 */
internal fun isChapterFileProblem(message: String): Boolean =
    "audio file missing" in message ||
        "audio file invalid" in message ||
        "text file missing" in message ||
        "text file invalid" in message ||
        "text file too large" in message

/**
 * Maps a saved position to a 0..1 progress fraction. No saved position (or a
 * non-positive total) means 0; positions past the end clamp to 1. A stream-only
 * save (sentence sid, position 0) returns null: the sid cannot map to ms
 * without the book's sentence count, which the library never reads (no chapter
 * JSON here), so the bar is hidden instead of showing a false 0%.
 */
internal fun progressFraction(durationMs: Long, progress: ProgressEntity?): Float? {
    if (progress != null && progress.sentenceSid != null && progress.positionMs == 0L) return null
    if (progress == null || durationMs <= 0L) return 0f
    return (progress.positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}
