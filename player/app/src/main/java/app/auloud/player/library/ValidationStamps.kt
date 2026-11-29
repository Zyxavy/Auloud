package app.auloud.player.library

import android.content.Context
import android.content.SharedPreferences

/**
 * Remembers, per book folder, the manifest mtime at which the book last
 * passed full validation, so rescan can skip the chapter-by-chapter text
 * check while the manifest is unchanged (a render or a re-send rewrites it).
 */
interface ValidationStamps {
    fun get(bundleDir: String): Long?
    fun put(bundleDir: String, manifestMtime: Long)
}

class PrefsValidationStamps(private val prefs: SharedPreferences) : ValidationStamps {

    override fun get(bundleDir: String): Long? =
        if (prefs.contains(bundleDir)) prefs.getLong(bundleDir, 0L) else null

    override fun put(bundleDir: String, manifestMtime: Long) {
        prefs.edit().putLong(bundleDir, manifestMtime).apply()
    }

    companion object {
        fun fromContext(context: Context): PrefsValidationStamps =
            PrefsValidationStamps(
                context.applicationContext.getSharedPreferences("validation_stamps", Context.MODE_PRIVATE)
            )
    }
}
