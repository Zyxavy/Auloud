package app.auloud.player.ui

import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderJobState

/** RD2: the four book states DESIGN.md names, always shown as words (never color alone). */
enum class BookStatus(val label: String) {
    Ready("Ready"),
    PartlyMade("Partly made"),
    LiveVoice("Live voice"),
    NotMade("Not made yet")
}

/**
 * RD3: library status from the manifest render_state plus the render job.
 * An unrendered book streams with an on-device voice; a job in flight on it
 * makes it partly made. NotMade is kept for screens that need it (RD5).
 */
fun bookStatusOf(renderState: String?, job: RenderJobProgress?): BookStatus {
    val jobActive = job != null && job.total > 0 && job.state in ACTIVE_JOB
    return when (renderState) {
        "partial" -> BookStatus.PartlyMade
        "none" -> if (jobActive) BookStatus.PartlyMade else BookStatus.LiveVoice
        else -> BookStatus.Ready
    }
}

private val ACTIVE_JOB = setOf(
    RenderJobState.RUNNING, RenderJobState.PAUSED, RenderJobState.INTERRUPTED, RenderJobState.QUEUED
)
