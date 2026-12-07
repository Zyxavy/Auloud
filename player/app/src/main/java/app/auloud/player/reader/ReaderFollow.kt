package app.auloud.player.reader

/**
 * RA5: pure follow/scroll rules (the Compose wiring lives in [ReaderScreen]).
 *
 * User scrolls are detected by touch source (drag), never by flag: only a
 * finger drag detaches, so programmatic auto-scrolls cannot cause a
 * jitter loop. These functions decide what the wiring does.
 *
 * API 24 safe: pure Kotlin.
 */

/**
 * The "back to now" button shows only when detached AND the current
 * sentence's block is off screen (unknown block counts as off screen —
 * safer to offer the way back).
 */
fun shouldShowBackToNow(
    follow: FollowState,
    currentBlockIndex: Int?,
    visibleBlocks: IntRange
): Boolean {
    if (follow != FollowState.Detached) return false
    if (currentBlockIndex == null) return true
    return currentBlockIndex !in visibleBlocks
}

/** Where to scroll: item index plus the `scrollOffset` for `animateScrollToItem`. */
data class AutoScrollTarget(val blockIndex: Int, val offsetPx: Int)

/**
 * Auto-scroll decision while following. [blockTopPx] is the sentence's
 * block top relative to the viewport (null when the block is not laid out,
 * i.e. off screen); [lineTopPx] the sentence's line top inside the block
 * (null when never measured, treated as the block top). Returns null when
 * the sentence line is already comfortably on screen (between the viewport
 * top and 60% down), so most sentences cost no scroll at all; otherwise the
 * target that lands the line in the upper third.
 */
fun autoScrollTarget(
    blockIndex: Int,
    blockTopPx: Int?,
    lineTopPx: Float?,
    viewportHeightPx: Int
): AutoScrollTarget? {
    if (blockTopPx != null && viewportHeightPx > 0) {
        val lineY = blockTopPx + (lineTopPx ?: 0f)
        if (lineY >= 0f && lineY <= viewportHeightPx * 0.6f) return null
    }
    return AutoScrollTarget(blockIndex, scrollOffsetForLine(lineTopPx ?: 0f, viewportHeightPx))
}

internal fun pageFollowTarget(
    blockIndex: Int,
    blockTopPx: Int?,
    lineTopPx: Float?,
    pageBottomPx: Int
): AutoScrollTarget? {
    val lineTop = lineTopPx ?: 0f
    if (blockTopPx != null && blockTopPx + lineTop >= 0 && blockTopPx + lineTop < pageBottomPx) {
        return null
    }
    return AutoScrollTarget(blockIndex, lineTop.toInt().coerceAtLeast(0))
}

/** Hide a partially visible line and let it start the next page. */
internal fun completeLinePageBottom(viewportBottom: Int, lineTop: Int, lineBottom: Int): Int =
    if (lineTop in 1 until viewportBottom && lineBottom > viewportBottom) lineTop else viewportBottom

internal data class ReaderPageAnchor(val chapterIndex: Int, val sid: Int, val offsetInSentence: Int)

/**
 * A scroll already heading to the identical target is left alone (no
 * cancel-restart churn); the same block with another offset restarts, since
 * a paragraph taller than the viewport needs later sentences brought in.
 */
fun shouldRestartAutoScroll(inFlight: AutoScrollTarget?, new: AutoScrollTarget): Boolean = inFlight != new

/**
 * Pixel offset for `animateScrollToItem(blockIndex, scrollOffset)` that
 * lands a sentence line in the upper third of the viewport: the item's top
 * ends `scrollOffset` pixels above the viewport top, so offset = lineTop −
 * viewport/3. Clamped to 0 (block top) for lines already in the top third.
 */
fun scrollOffsetForLine(lineTopPx: Float, viewportHeightPx: Int): Int {
    if (viewportHeightPx <= 0 || lineTopPx <= 0f) return 0
    return (lineTopPx - viewportHeightPx / 3f).toInt().coerceAtLeast(0)
}
