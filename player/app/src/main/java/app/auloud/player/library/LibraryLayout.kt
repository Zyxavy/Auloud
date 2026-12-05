package app.auloud.player.library

/** RD3: DESIGN.md Library layout. List under 600 dp, cover grid from 600 dp. */
enum class LibraryLayout { List, Grid }

const val GRID_BREAKPOINT_DP = 600
const val COVER_WIDTH_DP = 120
const val GRID_GAP_DP = 16

fun libraryLayoutFor(widthDp: Int): LibraryLayout =
    if (widthDp >= GRID_BREAKPOINT_DP) LibraryLayout.Grid else LibraryLayout.List

/** RD4: app navigation chrome. Bar under 600 dp, rail from 600 dp (the Tab E in landscape). */
enum class NavChrome { Bar, Rail }

fun navChromeFor(widthDp: Int): NavChrome =
    if (widthDp >= GRID_BREAKPOINT_DP) NavChrome.Rail else NavChrome.Bar

/** The rail shows from 600 dp unless the owner collapsed it; the bottom bar has no toggle. */
fun navRailVisible(widthDp: Int, collapsed: Boolean): Boolean =
    navChromeFor(widthDp) == NavChrome.Rail && !collapsed

/** Whole cover widths only, so covers are never stretched. */
fun gridColumnsFor(widthDp: Int): Int =
    ((widthDp - 2 * GRID_GAP_DP + GRID_GAP_DP) / (COVER_WIDTH_DP + GRID_GAP_DP)).coerceAtLeast(1)
