package app.auloud.player.reader

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Draw rect and page <-> screen hit mapping shared by rendering and selection. */
class PdfFrameTest {
    @Test fun tabletDetailCoversVisiblePixelsAtFiveTimesZoomAndRejectsOldPan() {
        val pane = IntSize(1200, 2000)
        val view = PdfViewport(zoom = 5f, crop = 13, x = .4f)
        fun tiles(x: Float) = frame(view.copy(x = x), 1200, -1800f, 7800f, 927, 1200).tiles(7, pane)
        val visible = tiles(view.x)
        assertEquals(listOf(1200, 800), visible.map { it.region.height })
        val f = frame(view, 1200, -1800f, 7800f, 927, 1200)
        for (tile in visible) {
            val r = tile.region
            assertEquals(1200, r.width)
            val point = Offset(210f, tile.offset.y + 500f)
            assertOffset(f.page(point)!!, Offset((r.left + 210) / r.pageWidth, (r.top + 500) / r.pageHeight))
        }
        val old = visible.first()
        val cache = PdfCache<Int>(100) { it }
        val wanted = tiles(.6f).map { PdfRequest(7, 1200, it) }
        assertTrue(!cache.publish(PdfRequest(7, 1200, old), 1, wanted))
    }

    @Test fun tabletFitWidthRefinesStretchedPreviewOnlyInsidePage() {
        val pane = IntSize(1200, 2000)
        val fit = frame(PdfViewport(), 1200, 400f, 1553f, 927, 1200)
        val tiles = fit.tiles(1, pane)
        assertEquals(listOf(400, 1600), tiles.map { it.offset.y })
        assertEquals(listOf(1200, 353), tiles.map { it.region.height })
        assertTrue(frame(PdfViewport()).tiles(1, IntSize(400, 600)).isEmpty())
    }

    @Test fun selectionHoldRespectsShortAndExtendedSystemTimeouts() {
        assertEquals(200L, pdfHoldMillis(200L))
        assertEquals(300L, pdfHoldMillis(500L))
        assertEquals(1000L, pdfHoldMillis(1000L))
    }

    private fun frame(
        view: PdfViewport,
        paneWidth: Int = 400,
        top: Float = 0f,
        height: Float = 600f,
        bitmapWidth: Int = 800,
        bitmapHeight: Int = 1200
    ) = PdfFrame(view, paneWidth, top, height, bitmapWidth, bitmapHeight)

    private fun assertOffset(expected: Offset, actual: Offset, tolerance: Float = .001f) {
        assertEquals("x", expected.x, actual.x, tolerance)
        assertEquals("y", expected.y, actual.y, tolerance)
    }

    private fun assertHitRoundTrip(frame: PdfFrame, hit: Offset, tolerance: Float = .05f) {
        val point = requireNotNull(frame.page(hit)) { "hit outside frame: $hit" }
        val screen = frame.screen(point.x, point.y)
        assertOffset(hit, screen, tolerance)
        assertOffset(point, requireNotNull(frame.page(screen)), .0005f)
    }

    @Test fun fitWidthCropAndPanMapVisiblePageToDrawRect() {
        val fit = frame(PdfViewport(crop = 10))
        assertEquals(IntOffset.Zero, fit.origin)
        assertEquals(IntSize(400, 600), fit.size)
        assertEquals(IntOffset(80, 120), fit.crop)
        assertEquals(IntSize(640, 960), fit.source)
        assertOffset(Offset.Zero, fit.screen(.1f, .1f))
        assertOffset(Offset(200f, 300f), fit.screen(.5f, .5f))
        assertOffset(Offset(400f, 600f), fit.screen(.9f, .9f))
        assertOffset(Offset(.1f, .1f), fit.page(Offset.Zero)!!)
        assertOffset(Offset(.5f, .5f), fit.page(Offset(200f, 300f))!!)
        assertNull(fit.page(Offset(-.01f, 0f)))
        assertNull(fit.page(Offset(400f, 0f)))
        assertNull(fit.page(Offset(0f, 600f)))
        // Page coordinates inside the discarded crop band land outside the draw rect.
        assertNull(fit.page(fit.screen(.05f, .5f)))
        assertNull(fit.page(fit.screen(.5f, .95f)))
    }

    @Test fun zoomPanAndScrollRoundTripFractionalHits() {
        val zoomed = PdfViewport(zoom = 2f, crop = 10)
        val left = frame(zoomed.copy(x = 0f), top = -120f, height = 1200f)
        val panned = frame(zoomed.copy(x = 1f), top = -120f, height = 1200f)
        assertEquals(IntOffset(0, -120), left.origin)
        assertEquals(IntOffset(-400, -120), panned.origin)
        assertEquals(IntSize(800, 1200), panned.size)
        assertOffset(Offset(.5f, .38f), panned.page(Offset(0f, 300f))!!)
        assertOffset(Offset(0f, 300f), panned.screen(.5f, .38f))
        assertEquals(-400f, panned.screen(.5f, .38f).x - left.screen(.5f, .38f).x, .001f)
        assertNull(panned.page(Offset(-400.01f, 300f)))
        assertNull(panned.page(Offset(400f, 300f)))
        assertHitRoundTrip(panned, Offset(-137.25f, 18.4f))
        assertHitRoundTrip(panned, Offset(317.75f, 911.6f))

        val view = PdfViewport(zoom = 1f, crop = 10).scroll(-450f, 2, 400) { 600f }
        assertEquals(.75f, view.y, .0001f)
        val scrolled = frame(view, top = -view.y * 600f, height = 600f)
        assertEquals(IntOffset(0, -450), scrolled.origin)
        assertOffset(Offset(.1f, .35f), scrolled.page(Offset(0f, -262.5f))!!)
        assertOffset(Offset(0f, -262.5f), scrolled.screen(.1f, .35f))
        assertNull(scrolled.page(Offset(0f, -450.01f)))
        assertNull(scrolled.page(Offset(0f, 150f)))
        assertHitRoundTrip(scrolled, Offset(123.4f, -77.8f))
    }

    @Test fun mixedPageScrollStacksFramesWithContinuousBoundaryHits() {
        val paneWidth = 400
        val zoom = 1.5f
        val aspects = listOf(1f, 1.5f, .75f)
        val heights = aspects.map { paneWidth * zoom * it }
        fun height(page: Int) = heights[page - 1]
        val view = PdfViewport(zoom = zoom, crop = 15)
        val shown = view.scroll(-750f, 3, 500, ::height)
        assertEquals(2, shown.page)
        assertEquals(150f / 900f, shown.y, .0001f)
        val top2 = -shown.y * height(shown.page)
        val first = frame(view, paneWidth, top2 - height(1), height(1), 800, 800)
        val second = frame(view, paneWidth, top2, height(2), 800, 1200)
        val third = frame(view, paneWidth, top2 + height(2), height(3), 800, 600)
        assertEquals(-750, first.origin.y)
        assertEquals(-150, second.origin.y)
        assertEquals(750, third.origin.y)
        assertEquals(first.origin.y + first.size.height, second.origin.y)
        assertEquals(second.origin.y + second.size.height, third.origin.y)
        // The shared edge y = -150 belongs to the lower page, not the one above it.
        assertNull(first.page(Offset(150f, -150f)))
        assertOffset(Offset(.4416667f, .15f), second.page(Offset(150f, -150f))!!, .0005f)
        assertOffset(Offset(150f, -150f), second.screen(.4416667f, .15f), .01f)
        assertNull(first.page(Offset(150f, 120f)))
        assertHitRoundTrip(second, Offset(150f, 120f))
        assertHitRoundTrip(first, Offset(150f, -400f))
    }

    @Test fun nonintegerGeometryAndEdgeHitsRoundTrip() {
        val f = frame(
            PdfViewport(zoom = 1.37f, crop = 13, x = .37f),
            paneWidth = 403, top = -127.4f, height = 593.7f,
            bitmapWidth = 807, bitmapHeight = 1193
        )
        assertTrue(f.origin.x in -56..-54)
        assertEquals(-127, f.origin.y)
        assertEquals(IntSize(552, 594), f.size)
        assertEquals(IntOffset(104, 155), f.crop)
        assertEquals(IntSize(599, 883), f.source)

        val pagePoint = Offset(.371f, .618f)
        val screen = f.screen(pagePoint.x, pagePoint.y)
        assertOffset(pagePoint, f.page(screen)!!, .0005f)
        assertHitRoundTrip(f, Offset(f.origin.x + 137.3f, f.origin.y + 211.7f))

        val left = f.origin.x.toFloat()
        val right = left + f.size.width
        val top = f.origin.y.toFloat()
        val bottom = top + f.size.height
        assertOffset(Offset(104f / 807f, 155f / 1193f), f.page(Offset(left, top))!!)
        assertOffset(
            Offset(703f / 807f, 1038f / 1193f),
            f.page(Offset(right - .01f, bottom - .01f))!!,
            .001f
        )
        assertNull(f.page(Offset(left - .01f, top + 10f)))
        assertNull(f.page(Offset(right, top + 10f)))
        assertNull(f.page(Offset(left + 10f, top - .01f)))
        assertNull(f.page(Offset(left + 10f, bottom)))
        assertNull(f.page(f.screen(.05f, .5f)))
        assertNull(f.page(f.screen(.95f, .5f)))
        assertNull(f.page(f.screen(.5f, .05f)))
        assertNull(f.page(f.screen(.5f, .95f)))
    }

    @Test fun pinchZoomKeepsAnchorUnderFingerAcrossFrames() {
        val paneWidth = 400
        val aspect = 2f
        val before = PdfViewport(zoom = 1f, crop = 10, x = .5f)
        val height: (Int) -> Float = { 800f }
        val after = before.pinch(2f, 300f, 200f, 300f, 200f, paneWidth, 600, 2, height)
        assertEquals(2f, after.zoom, 0f)
        assertEquals(.75f, after.x, .0001f)
        assertEquals(.125f, after.y, .0001f)
        val first = frame(before, paneWidth, 0f, 800f, 800, 1600)
        val afterHeight = paneWidth * after.zoom * aspect
        val second = frame(after, paneWidth, -after.y * afterHeight, afterHeight, 800, 1600)
        val anchor = first.page(Offset(300f, 200f))!!
        assertOffset(Offset(.7f, .3f), anchor)
        assertOffset(Offset(300f, 200f), second.screen(anchor.x, anchor.y), .01f)
        assertOffset(anchor, second.page(Offset(300f, 200f))!!, .0005f)
    }
}
