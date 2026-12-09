package app.auloud.player.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderPaginationTest {
    @Test
    fun markBeatsRestorationAndRejectsAReusedSidFromAnotherChapter() {
        val locations = mapOf(1 to SentenceIndex.SentenceLocation(0, 0), 2 to SentenceIndex.SentenceLocation(0, 1))
        val restoration = ReaderPageAnchor(4, 1, 11)
        val mark = ReaderPageAnchor(4, 2, 7)

        assertEquals(mark, readerNavigationTarget(mark, restoration, 4, locations))
        assertEquals(restoration, readerNavigationTarget(mark.copy(chapterIndex = 3), restoration, 4, locations))
        assertEquals(null, readerNavigationTarget(mark, restoration, 5, locations))
    }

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
