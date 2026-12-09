package app.auloud.player.settings

import android.content.Context
import android.content.SharedPreferences
import app.auloud.player.playback.DEFAULT_SPEED
import app.auloud.player.playback.clampSpeed
import app.auloud.player.reader.ReaderFontSize
import app.auloud.player.reader.ReaderLineSpacing
import app.auloud.player.reader.ReaderMode
import app.auloud.player.reader.ReaderPageAnchor

/**
 * RA7: [ReaderModeStore] on framework `SharedPreferences` (no new
 * dependency), sharing the `auloud_settings` file under its own keys.
 * An unknown stored mode falls back to [ReaderMode.ReadListen].
 *
 * API 24 safe: `SharedPreferences` only.
 */
class PrefsReaderModeStore(
    private val prefs: SharedPreferences
) : ReaderModeStore {

    override fun mode(): ReaderMode = savedMode(KEY_MODE) ?: ReaderMode.ReadListen

    override fun setMode(mode: ReaderMode) {
        prefs.edit().putString(KEY_MODE, mode.name).apply()
    }

    internal fun bookMode(bookId: String, fallback: ReaderMode = mode()): ReaderMode =
        savedMode("reader_mode_$bookId") ?: fallback

    internal fun setBookMode(bookId: String, mode: ReaderMode) {
        prefs.edit().putString(KEY_MODE, mode.name).putString("reader_mode_$bookId", mode.name).apply()
    }

    internal fun rememberBookMode(bookId: String, mode: ReaderMode) {
        prefs.edit().putString("reader_mode_$bookId", mode.name).apply()
    }

    private fun savedMode(key: String): ReaderMode? =
        prefs.getString(key, null)?.let { name -> ReaderMode.entries.firstOrNull { it.name == name } }

    override fun keepScreenOn(): Boolean =
        prefs.getBoolean(KEY_KEEP_SCREEN_ON, true)

    override fun setKeepScreenOn(keepOn: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, keepOn).apply()
    }

    override fun playbackSpeed(): Float =
        clampSpeed(prefs.getFloat(KEY_SPEED, DEFAULT_SPEED))

    override fun setPlaybackSpeed(speed: Float) {
        prefs.edit().putFloat(KEY_SPEED, clampSpeed(speed)).apply()
    }

    override fun fontSize(): ReaderFontSize {
        return try {
            ReaderFontSize.valueOf(prefs.getString(KEY_FONT_SIZE, null) ?: "")
        } catch (_: Exception) {
            ReaderFontSize.Medium
        }
    }

    override fun setFontSize(size: ReaderFontSize) {
        prefs.edit().putString(KEY_FONT_SIZE, size.name).apply()
    }

    override fun dialogueMarking(): Boolean =
        prefs.getBoolean(KEY_DIALOGUE_MARKING, true)

    override fun setDialogueMarking(marked: Boolean) {
        prefs.edit().putBoolean(KEY_DIALOGUE_MARKING, marked).apply()
    }

    override fun readerSepia(): Boolean = prefs.getBoolean(KEY_SEPIA, false)

    override fun setReaderSepia(sepia: Boolean) {
        prefs.edit().putBoolean(KEY_SEPIA, sepia).apply()
    }

    override fun lineSpacing(): ReaderLineSpacing {
        return try {
            ReaderLineSpacing.valueOf(prefs.getString(KEY_LINE_SPACING, null) ?: "")
        } catch (_: Exception) {
            ReaderLineSpacing.Normal
        }
    }

    override fun setLineSpacing(spacing: ReaderLineSpacing) {
        prefs.edit().putString(KEY_LINE_SPACING, spacing.name).apply()
    }

    override fun speakerNames(): Boolean = prefs.getBoolean(KEY_SPEAKER_NAMES, true)

    override fun setSpeakerNames(show: Boolean) {
        prefs.edit().putBoolean(KEY_SPEAKER_NAMES, show).apply()
    }

    override fun pagedReading(): Boolean = prefs.getBoolean(KEY_PAGED_READING, false)

    override fun setPagedReading(paged: Boolean) {
        prefs.edit().putBoolean(KEY_PAGED_READING, paged).apply()
    }

    internal fun readPageAnchor(bookId: String): ReaderPageAnchor? {
        val parts = prefs.getString("reader_page_$bookId", null)?.split(':') ?: return null
        if (parts.size != 3) return null
        val chapter = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val sid = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val offset = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return ReaderPageAnchor(chapter, sid, offset)
    }

    internal fun savePageAnchor(bookId: String, anchor: ReaderPageAnchor) {
        prefs.edit().putString(
            "reader_page_$bookId", "${anchor.chapterIndex}:${anchor.sid}:${anchor.offsetInSentence}"
        ).apply()
    }

    companion object {
        const val PREFS_NAME = "auloud_settings"
        const val KEY_MODE = "reader_mode"
        const val KEY_KEEP_SCREEN_ON = "reader_keep_screen_on"
        const val KEY_SPEED = "playback_speed"
        const val KEY_FONT_SIZE = "reader_font_size"
        const val KEY_DIALOGUE_MARKING = "reader_dialogue_marking"
        const val KEY_SEPIA = "reader_sepia"
        const val KEY_LINE_SPACING = "reader_line_spacing"
        const val KEY_SPEAKER_NAMES = "reader_speaker_names"
        private const val KEY_PAGED_READING = "reader_paged"

        fun fromContext(context: Context): PrefsReaderModeStore =
            PrefsReaderModeStore(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            )
    }
}
