package app.auloud.player.library

/** RD3: DESIGN.md Library layout. List under 600 dp, cover grid from 600 dp. */
enum class LibraryLayout { List, Grid }

const val GRID_BREAKPOINT_DP = 600
const val COVER_WIDTH_DP = 120
const val GRID_GAP_DP = 16

fun libraryLayoutFor(widthDp: Int): LibraryLayout =
    if (widthDp >= GRID_BREAKPOINT_DP) LibraryLayout.Grid else LibraryLayout.List

/** Whole cover widths only, so covers are never stretched. */
fun gridColumnsFor(widthDp: Int): Int =
    ((widthDp - 2 * GRID_GAP_DP + GRID_GAP_DP) / (COVER_WIDTH_DP + GRID_GAP_DP)).coerceAtLeast(1)
