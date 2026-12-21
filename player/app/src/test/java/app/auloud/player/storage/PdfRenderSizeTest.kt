package app.auloud.player.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfRenderSizeTest {
    @Test
    fun fitsPaneAndPreservesAspectRatio() {
        assertEquals(630 to 815, pdfRenderSize(612, 792, 630))
        assertEquals(540 to 699, pdfRenderSize(612, 792, 540))
        assertEquals(780 to 1009, pdfRenderSize(612, 792, 780))
    }

    @Test
    fun zoomAndLargePanesRespectLongEdgeLimit() {
        assertEquals(927 to 1200, pdfRenderSize(612, 792, 945))
        assertEquals(1200 to 927, pdfRenderSize(792, 612, 2000))
        assertEquals(1 to 1200, pdfRenderSize(1, 10000, 1000))
        assertEquals(1 to 1, pdfRenderSize(10000, 1, 1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnmeasuredPane() {
        pdfRenderSize(612, 792, 0)
    }
}
