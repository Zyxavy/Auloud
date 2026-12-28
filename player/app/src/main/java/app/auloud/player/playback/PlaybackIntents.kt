package app.auloud.player.playback

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * ST5: stable service-intent surface for [PlaybackService].
 *
 * The service class carries media3's `UnstableApi` marker (it hosts the
 * live-stream player), so UI code must not name the service class or its
 * companion constants: every such reference would need the marker too.
 * Everything here is stable: the extras the service honors plus builders
 * that address the service by package/class-name string instead of a
 * class literal. The string values stay exactly as before (a running
 * service reads the same extras).
 *
 * API 24 safe: intents and component names only.
 */
object PlaybackIntents {

    fun startFromReader(context: Context, intent: Intent): Boolean {
        val started = try {
            context.startService(intent) != null
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!started) {
            Toast.makeText(context, "Could not start playback. Reopen the book and try again.", Toast.LENGTH_LONG).show()
        }
        return started
    }

    /** Manifest `id` of the book to load. */
    const val EXTRA_BOOK_ID = "app.auloud.player.extra.BOOK_ID"

    /** A [SleepOption] name (sleep timer command). */
    const val EXTRA_SLEEP_OPTION = "app.auloud.player.extra.SLEEP_OPTION"

    /** 0-based manifest chapter position for a playback jump. */
    const val EXTRA_STREAM_CHAPTER = "app.auloud.player.extra.STREAM_CHAPTER"

    internal const val EXTRA_SENTENCE_SID = "app.auloud.player.extra.SENTENCE_SID"
    internal const val EXTRA_SENTENCE_START_MS = "app.auloud.player.extra.SENTENCE_START_MS"
    internal const val EXTRA_BUNDLE_UPDATED = "app.auloud.player.extra.BUNDLE_UPDATED"
    internal const val EXTRA_PDF_TOKEN = "app.auloud.player.extra.PDF_TOKEN"

    /** Opening [EXTRA_BOOK_ID] stops a live stream owned by another book. */
    const val EXTRA_STOP_STREAM_IF_OTHER = "app.auloud.player.extra.STOP_STREAM_IF_OTHER"

    /** C5: proves a command came from this app; the service is exported for MediaSession. */
    const val EXTRA_TOKEN = "app.auloud.player.extra.TOKEN"

    /** Random per process: other apps cannot read or guess it. */
    val processToken: String = java.util.UUID.randomUUID().toString()

    fun isTrustedToken(supplied: String?): Boolean = supplied != null && supplied == processToken

    /** Explicit intent for the playback service (stable class address), carrying the C5 token. */
    fun serviceIntent(appContext: Context): Intent = Intent()
        .setClassName(appContext.packageName, SERVICE_CLASS_NAME)
        .putExtra(EXTRA_TOKEN, processToken)

    internal fun bundleUpdated(appContext: Context, bookId: String): Intent = serviceIntent(appContext)
        .putExtra(EXTRA_BOOK_ID, bookId)
        .putExtra(EXTRA_BUNDLE_UPDATED, true)

    internal fun playSentence(
        appContext: Context, bookId: String, chapterIndex: Int, sid: Int, startMs: Long?
    ): Intent = serviceIntent(appContext)
        .putExtra(EXTRA_BOOK_ID, bookId)
        .putExtra(EXTRA_STREAM_CHAPTER, chapterIndex)
        .putExtra(EXTRA_SENTENCE_SID, sid)
        .apply { startMs?.let { putExtra(EXTRA_SENTENCE_START_MS, it) } }

    /** WP24 (PDF5): isolated on-demand preview speech using a one-shot in-process token. */
    fun playPdf(context: Context, token: String): Intent = serviceIntent(context)
        .putExtra(EXTRA_PDF_TOKEN, token)

    /** Component for the media-session token (stable class address). */
    fun serviceComponent(appContext: Context): ComponentName =
        ComponentName(appContext.packageName, SERVICE_CLASS_NAME)

    private const val SERVICE_CLASS_NAME = "app.auloud.player.playback.PlaybackService"
}
