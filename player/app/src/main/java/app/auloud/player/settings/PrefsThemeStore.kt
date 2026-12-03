package app.auloud.player.settings

import android.content.Context
import android.content.SharedPreferences
import app.auloud.player.ui.theme.ThemeMode

/**
 * RD1: theme choice (System, Light, Dark) on framework `SharedPreferences`,
 * sharing the `auloud_settings` file. An unknown stored value means System.
 *
 * API 24 safe: `SharedPreferences` only.
 */
class PrefsThemeStore(private val prefs: SharedPreferences) {

    fun mode(): ThemeMode =
        ThemeMode.values().firstOrNull { it.name == prefs.getString(KEY_THEME_MODE, null) }
            ?: ThemeMode.System

    fun setMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    companion object {
        const val PREFS_NAME = "auloud_settings"
        const val KEY_THEME_MODE = "theme_mode"

        fun fromContext(context: Context): PrefsThemeStore =
            PrefsThemeStore(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
