package app.auloud.player.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderPaginationTest {
    @Test
    fun cutUsesFirstIncompleteLineWithoutMakingAnEmptyPage() {
        assertEquals(92, completeLinePageBottom(100, 92, 113))
        assertEquals(100, completeLinePageBottom(100, 78, 100))
        assertEquals(100, completeLinePageBottom(100, 0, 113))
    }

    @Test
    fun followTurnsOnlyWhenTheSpokenLineIsOutsideThePage() {
        assertEquals(null, pageFollowTarget(1, -70, 140f, 100))
        assertEquals(AutoScrollTarget(1, 170), pageFollowTarget(1, -70, 170f, 100))
        assertEquals(AutoScrollTarget(1, 25), pageFollowTarget(1, -70, 25f, 100))
    }
}
