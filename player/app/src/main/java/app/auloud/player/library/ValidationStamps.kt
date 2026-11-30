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

/**
 * [version] (the app version code) is part of every stamp, so an app update
 * (new validator rules) revalidates every book once.
 */
class PrefsValidationStamps(
    private val prefs: SharedPreferences,
    private val version: Int
) : ValidationStamps {

    private fun stamp(manifestMtime: Long) = "$version:$manifestMtime"

    override fun get(bundleDir: String): Long? =
        prefs.getString(bundleDir, null)?.takeIf { it.startsWith("$version:") }
            ?.substringAfter(':')?.toLongOrNull()

    override fun put(bundleDir: String, manifestMtime: Long) {
        prefs.edit().putString(bundleDir, stamp(manifestMtime)).apply()
    }

    companion object {
        fun fromContext(context: Context, version: Int): PrefsValidationStamps =
            PrefsValidationStamps(
                context.applicationContext.getSharedPreferences("validation_stamps", Context.MODE_PRIVATE),
                version
            )
    }
}
