package app.auloud.player.ui

/** RD2: the four book states DESIGN.md names, always shown as words (never color alone). */
enum class BookStatus(val label: String) {
    Ready("Ready"),
    PartlyMade("Partly made"),
    LiveVoice("Live voice"),
    NotMade("Not made yet")
}
