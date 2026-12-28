package app.auloud.player.reader

import org.junit.Assert.*
import org.junit.Test

class PdfViewportTest {
    @Test fun offCenterPinchAndPanRoundTripAcrossMixedPageHeights() {
        val heights = listOf(300f, 150f, 900f)
        val start = PdfViewport(y = .8f)
        val enlarged = start.pinch(2f, 100f, 500f, 120f, 440f, 400, 600, 3) { heights[it - 1] }
        assertEquals(2f, enlarged.zoom, 0f)
        assertEquals(.2f, enlarged.x, .0001f)
        assertEquals(3, enlarged.page)
        // The point was 290 px into page 3. At twice the size it sits 440 px below the top.
        assertEquals(440f, 290f * 2 - enlarged.y * 1800f, .001f)
        val restored = enlarged.pinch(.5f, 120f, 440f, 100f, 500f, 400, 600, 3) {
            heights[it - 1] * enlarged.zoom
        }
        assertEquals(1f, restored.zoom, 0f)
        assertEquals(.5f, restored.x, 0f)
        assertEquals(start.page, restored.page)
        assertEquals(start.y, restored.y, .0001f)
    }

    @Test fun twoFingerPanAndZoomRespectPageAndScaleLimits() {
        val start = PdfViewport(zoom = 2f, y = .25f, paged = true)
        val moved = start.pinch(1f, 80f, 100f, 140f, 60f, 400, 600, 2) { 1000f }
        assertEquals(.35f, moved.x, .0001f)
        assertEquals(.29f, moved.y, .0001f)
        val capped = start.pinch(4f, 80f, 100f, 80f, 100f, 400, 600, 2) { 1000f }
        assertEquals(5f, capped.zoom, 0f)
        assertEquals(620f / 1600f, capped.x, .0001f)
        assertEquals(775f / 2500f, capped.y, .0001f)
        val bottom = start.pinch(1f, 390f, 590f, 10f, 10f, 400, 600, 2) { 1000f }
        assertEquals(start.copy(x = 1f, y = .4f), bottom)
        val top = start.pinch(1f, 10f, 10f, 390f, 590f, 400, 600, 2) { 1000f }
        assertEquals(start.copy(x = 0f, y = 0f), top)
        for (scale in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f)) {
            assertEquals(start, start.pinch(scale, 80f, 100f, 140f, 60f, 400, 600, 2) { 1000f })
        }
    }

    @Test fun lateJumpRejectsInFlightPagesAndOldZoom() {
        val cache = PdfCache<Int>(100) { 1 }
        val late = PdfViewport(page = 900, zoom = 2f).requests(800, 900, 1000) { 1400f }
        assertEquals(listOf(PdfRequest(900, 1200), PdfRequest(901, 1200)), late)
        for (page in 1..899) {
            assertFalse(cache.publish(PdfRequest(page, 1200), page, late))
        }
        assertFalse(cache.publish(PdfRequest(900, 800), 900, late))
        assertTrue(cache.publish(late.first(), 900, late))
        assertEquals(900, cache[late.first()])
        assertEquals(1L, cache.bytes)
    }

    @Test fun repeatedZoomAndReverseJumpsKeepCurrentPageWithinBudget() {
        val limit = pdfCacheBudget(96L shl 20)
        val cache = PdfCache<Int>(limit) { it }
        val largest = 1200 * 1200 * 4
        repeat(3) {
            for (page in (1..100) + (100 downTo 1)) {
                val view = PdfViewport(page, zoom = 1f + page % 5, crop = 20)
                val keys = view.requests(700, 800, 1000) { 900f }
                for (key in keys) assertTrue(cache.publish(key, largest, keys))
                assertEquals(largest, cache[keys.first()])
                assertTrue(cache.bytes <= limit)
            }
        }
        val key = PdfRequest(1, 1200)
        assertFalse(cache.publish(key, limit.toInt() + 1, listOf(key)))
        assertEquals(24L shl 20, pdfCacheBudget(Long.MAX_VALUE))
    }

    @Test fun mixedPagesScrollBothWaysAndPagedModeStopsAtBottom() {
        val heights = listOf(300f, 150f, 900f)
        fun height(page: Int) = heights[page - 1]
        val view = PdfViewport()
        assertEquals(listOf(1, 2, 3), view.requests(400, 600, 3, ::height).map { it.page })
        val scrolled = view.scroll(-540f, 3, 600, ::height)
        assertEquals(3, scrolled.page)
        assertEquals(.1f, scrolled.y, .001f)
        assertEquals(view, scrolled.scroll(540f, 3, 600, ::height))
        val paged = view.copy(paged = true)
        assertEquals(paged, paged.scroll(-540f, 3, 600, ::height))
        assertEquals(1200, view.copy(zoom = 5f).renderWidth(Int.MAX_VALUE))
    }

    @Test fun reopenPreservesManualViewportButPreviewAndFollowingRespectTheirOwners() {
        val saved = PdfViewport(900, 3f, 15, .8f, .4f, paged = true, night = true, following = false)
        assertEquals(saved, PdfViewport.restore(saved.encode(), null, 42))
        assertEquals(saved, PdfViewport.restore(saved.encode(), 900, null))
        assertEquals(saved.at(1), PdfViewport.restore(saved.encode(), 1, null))
        val follow = saved.copy(following = true)
        assertEquals(follow.at(42), PdfViewport.restore(follow.encode(), null, 42))
        assertEquals(PdfViewport(), PdfViewport.restore(null, 1, null))
        assertEquals(PdfViewport(page = 5), PdfViewport.restore("broken", null, 5))
    }

    @Test
    fun colorModesPreserveOldNightPreferencesAndPageGeometry() {
        val old = PdfViewport(page = 7, zoom = 2f, night = true)
        assertEquals(old, PdfViewport.restore("7|2.0|0|0.5|0.0|false|true|true", null, null))
        for (paper in PdfPaper.entries) {
            val saved = old.copy(paper = paper, night = paper.dark)
            assertEquals(saved, PdfViewport.restore(saved.encode(), null, null))
            assertEquals(saved.at(8), PdfViewport.restore(saved.encode(), 8, null))
        }
    }
}
