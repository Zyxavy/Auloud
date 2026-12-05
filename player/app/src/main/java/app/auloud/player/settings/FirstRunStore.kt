package app.auloud.player.settings

import android.content.Context
import android.content.SharedPreferences

/** RD10a: remembers that the first-run pages are finished (or not needed). */
interface FirstRunStore {
    fun isDone(): Boolean
    fun markDone()
}

/** RD10: first run shows only on a fresh install; an update (install time differs from update time) skips it. */
fun shouldShowFirstRun(done: Boolean, firstInstallTime: Long, lastUpdateTime: Long): Boolean =
    !done && firstInstallTime == lastUpdateTime

/** [FirstRunStore] on framework `SharedPreferences`, sharing the `auloud_settings` file. API 24 safe. */
class PrefsFirstRunStore(private val prefs: SharedPreferences) : FirstRunStore {

    override fun isDone(): Boolean = prefs.getBoolean(KEY_FIRST_RUN_DONE, false)

    override fun markDone() {
        prefs.edit().putBoolean(KEY_FIRST_RUN_DONE, true).apply()
    }

    companion object {
        const val PREFS_NAME = "auloud_settings"
        const val KEY_FIRST_RUN_DONE = "first_run_done"

        fun fromContext(context: Context): PrefsFirstRunStore =
            PrefsFirstRunStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
