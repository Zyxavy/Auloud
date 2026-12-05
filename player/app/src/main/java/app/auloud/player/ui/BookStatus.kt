package app.auloud.player.ui

import app.auloud.player.render.RenderJobProgress
import app.auloud.player.render.RenderJobState
import app.auloud.player.render.renderChipText

/** RD2: the four book states DESIGN.md names, always shown as words (never color alone). */
enum class BookStatus(val label: String) {
    Ready("Ready"),
    PartlyMade("Partly made"),
    LiveVoice("Live voice"),
    NotMade("Not made yet")
}

/**
 * RD3: library status from the manifest render_state plus the render job, or
 * null (no chip) when the state is unknown: unscanned or legacy books, and
 * missing folders. An unrendered book streams with an on-device voice; an
 * active job on it makes it partly made. NotMade is kept for RD5.
 */
fun bookStatusOf(renderState: String?, job: RenderJobProgress?, isMissing: Boolean = false): BookStatus? {
    if (isMissing) return null
    return when (renderState) {
        "complete" -> BookStatus.Ready
        "partial" -> BookStatus.PartlyMade
        "none" -> if (isActive(job)) BookStatus.PartlyMade else BookStatus.LiveVoice
        else -> null
    }
}

private val ACTIVE_JOB = setOf(
    RenderJobState.RUNNING, RenderJobState.PAUSED, RenderJobState.INTERRUPTED, RenderJobState.QUEUED
)

private fun isActive(job: RenderJobProgress?) = job != null && job.total > 0 && job.state in ACTIVE_JOB

/** Extra line next to the status chip: only a live job ("Making audio 42%") or a failure. */
fun renderJobLine(job: RenderJobProgress?): String? =
    if (job != null && (isActive(job) || (job.total > 0 && job.state == RenderJobState.FAILED))) {
        renderChipText(null, job)
    } else null
