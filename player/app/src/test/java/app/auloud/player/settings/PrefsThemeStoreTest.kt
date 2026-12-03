package app.auloud.player.settings

import app.auloud.player.storage.FakeSharedPreferences
import app.auloud.player.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** RD1: theme preference store on plain JVM (fake prefs, no Robolectric). */
class PrefsThemeStoreTest {

    @Test
    fun default_followsSystem() {
        assertEquals(ThemeMode.System, PrefsThemeStore(FakeSharedPreferences()).mode())
    }

    @Test
    fun mode_roundTripsEveryValueAcrossStoreInstances() {
        val prefs = FakeSharedPreferences()
        for (mode in ThemeMode.values()) {
            PrefsThemeStore(prefs).setMode(mode)
            assertEquals(mode, PrefsThemeStore(prefs).mode())
        }
    }

    @Test
    fun unknownStoredValue_fallsBackToSystem() {
        val prefs = FakeSharedPreferences()
        prefs.edit().putString(PrefsThemeStore.KEY_THEME_MODE, "Sepia").apply()
        assertEquals(ThemeMode.System, PrefsThemeStore(prefs).mode())
    }
}
