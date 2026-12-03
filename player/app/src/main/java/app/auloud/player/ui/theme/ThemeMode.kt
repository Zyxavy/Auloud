package app.auloud.player.ui.theme

/** RD1: the user's theme choice. [System] follows the device night mode. */
enum class ThemeMode { System, Light, Dark }

/** Pure scheme selection, so it tests without Compose or a device. */
fun useDarkTheme(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
    ThemeMode.System -> systemDark
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}
