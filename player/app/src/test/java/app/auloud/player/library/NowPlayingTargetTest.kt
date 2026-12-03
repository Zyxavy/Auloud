package app.auloud.player.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** RD4: Now playing tab rule. Null target means the tab is disabled. */
class NowPlayingTargetTest {
    @Test fun nothingLoadedNothingOpenIsDisabled() = assertNull(nowPlayingTarget(null, null))

    @Test fun loadedBookIsTheTarget() = assertEquals("a", nowPlayingTarget("a", null))

    @Test fun openBookWinsOverLoaded() = assertEquals("b", nowPlayingTarget("a", "b"))

    @Test fun openBookEnablesTabWithNothingLoaded() = assertEquals("b", nowPlayingTarget(null, "b"))
}
