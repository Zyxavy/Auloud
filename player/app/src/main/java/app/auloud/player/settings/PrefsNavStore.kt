package app.auloud.player.settings

import android.content.Context
import android.content.SharedPreferences

/** Whether the navigation rail is collapsed, on the shared `auloud_settings` prefs. API 24 safe. */
class PrefsNavStore(private val prefs: SharedPreferences) {

    fun railCollapsed(): Boolean = prefs.getBoolean(KEY_RAIL_COLLAPSED, false)

    fun setRailCollapsed(collapsed: Boolean) {
        prefs.edit().putBoolean(KEY_RAIL_COLLAPSED, collapsed).apply()
    }

    companion object {
        const val KEY_RAIL_COLLAPSED = "nav_rail_collapsed"

        fun fromContext(context: Context): PrefsNavStore =
            PrefsNavStore(context.getSharedPreferences(PrefsThemeStore.PREFS_NAME, Context.MODE_PRIVATE))
    }
}
