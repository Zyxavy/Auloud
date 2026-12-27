package app.auloud.player.reader

/**
 * RA7: pure mode rules (the screens own the side effects).
 *
 * One saved position is shared across all modes by construction — the
 * position always comes from playback (or the saved progress it restores),
 * never from the mode — so switching modes only changes what plays and
 * what shows, never where you are.
 *
 * Finished-book detection lives with playback
 * ([app.auloud.player.playback.isFinishedBook], D-028).
 *
 * API 24 safe: pure Kotlin.
 */

/** RD5c: Read is no longer offered; a saved Read opens as Read along (no pause, no play). */
fun shownMode(saved: ReaderMode, requested: ReaderMode? = null): ReaderMode =
    when (val mode = requested ?: saved) {
        ReaderMode.Read -> ReaderMode.ReadListen
        else -> mode
    }

/** Entering Read pauses the audio; leaving it resumes (the screens do this). */
fun shouldPauseForMode(mode: ReaderMode): Boolean = mode == ReaderMode.Read

/**
 * The keep-screen-on setting applies only while the reader is visible:
 * Read and Read + listen, never Listen (the screen may turn off there).
 */
fun shouldKeepScreenOn(mode: ReaderMode, setting: Boolean): Boolean =
    setting && mode != ReaderMode.Listen

/**
 * IN9: whether the Listen and Read + listen modes are available for a book.
 *
 * Rendered books (1.x, whose `render_state` is null, and 2.0 `complete`)
 * can listen; unrendered (`none`) and partially rendered (`partial`) books
 * are read-only until Slice 10 renders audio. Unknown values are treated
 * as unavailable (safe side: no audio assumed).
 */
fun isListenAvailable(renderState: String?): Boolean =
    renderState == null || renderState == "complete"

/**
 * RN9 fix: whether a book opens the render hub ([PartialBookScreen]).
 *
 * Both `none` (fresh imports, the common case) and `partial` books open
 * the hub: the panel plus per-chapter Read/Listen routing. Rendered
 * books (1.x null, 2.0 `complete`) and unknown values do not.
 */
fun shouldOpenRenderHub(renderState: String?): Boolean =
    renderState == "none" || renderState == "partial"

