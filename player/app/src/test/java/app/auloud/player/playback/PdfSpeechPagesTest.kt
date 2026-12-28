package app.auloud.player.playback

import app.auloud.player.reader.PdfGlyph
import app.auloud.player.reader.PdfSelection
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class PdfSpeechPagesTest {
    @Test fun excerptSpeaksOnlySelectedCharactersAndPreservesResume() {
        val text = "One two. Three four."
        val selection = PdfSelection(listOf(PdfGlyph(text, .1f, .1f, .9f, .2f)))
        val excerpt = checkNotNull(PdfSpeechPage.excerpt(selection, 4..13))
        assertEquals(listOf("two.", "Three"), excerpt.sentences.map { it.text })
        assertNull(PdfSpeechPage.excerpt(selection, 3..3))
        val saved = PdfSpeechBridge.lastAudible.value
        val request = PdfSpeechRequest("selection", 1, 1, 1, excerpt) { error("single page") }
        PdfSpeechBridge.take(PdfSpeechBridge.offer(request))
        try {
            PdfSpeechBridge.publish(request, 1, 1, excerpt.text)
            assertEquals(saved, PdfSpeechBridge.lastAudible.value)
        } finally {
            PdfSpeechBridge.clear(request)
        }
    }

    @Test fun uncertainOrderStillUsesExactExtractedSentenceOffsets() {
        val selection = PdfSelection(listOf(
            PdfGlyph("A", .1f, .1f, .12f, .12f),
            PdfGlyph("B", .101f, .101f, .121f, .121f)
        ))
        assertTrue(selection.uncertain)
        val speech = checkNotNull(PdfSpeechPage.from(selection))
        assertEquals(selection.text, speech.text)
        assertEquals(1, speech.sidAt(1))
        assertEquals(selection.sentence(1), speech.ranges.single())
    }

    private fun page(text: String): PdfSpeechPage = checkNotNull(
        PdfSpeechPage.from(PdfSelection(text.mapIndexed { i, c ->
            PdfGlyph(c.toString(), i * .01f, .2f, (i + 1) * .01f, .22f)
        }))
    )

    @Test fun selectsSecondOccurrenceAndDoesNotHighlightPreload(): Unit = runBlocking {
        val first = page("Repeat this. Repeat this.")
        val start = first.text.lastIndexOf("this")
        assertEquals(2, first.sidAt(start))
        assertNull(first.sidAt(-1))
        val ahead = CompletableDeferred<Int>()
        val request = PdfSpeechRequest("preview:late", 900, 2, 1000, first) {
            ahead.complete(it)
            page("Later.")
        }
        val token = PdfSpeechBridge.offer(request)
        assertSame(request, PdfSpeechBridge.take(token))
        try {
            assertNull(PdfSpeechBridge.take(token))
            assertSame(first, request.load(900))
            assertEquals(901, withTimeout(3000) { ahead.await() })
            assertNull(PdfSpeechBridge.state.value?.speaking)
            PdfSpeechBridge.publish(request, 900, 2, "Changed.")
            assertNull(PdfSpeechBridge.state.value?.speaking)
            PdfSpeechBridge.publish(request, 900, 2, first.text)
            val spoken = requireNotNull(PdfSpeechBridge.state.value?.speaking)
            assertEquals(13..24, spoken.range)
            assertEquals("Repeat this.", spoken.text.substring(spoken.range))
            assertEquals("Later.", request.load(901)?.text)
            assertSame(spoken, PdfSpeechBridge.state.value?.speaking)
        } finally {
            PdfSpeechBridge.clear(request)
        }
    }

    @Test fun loadsOnlyOnePageAheadAndReusesBlankResult(): Unit = runBlocking {
        val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val first = page("End of chapter.")
        val request = PdfSpeechRequest("preview:blank", 20, 1, 22, first) {
            calls.add(it)
            if (it == 21) null else page("Next chapter.")
        }
        try {
            assertSame(first, request.load(20))
            assertNull(request.load(21))
            assertNull(request.load(21))
            assertEquals("Next chapter.", request.load(22)?.text)
            assertEquals(listOf(21, 22), calls.toList())
            assertNull(request.audible(20, 1, first.text))
        } finally {
            request.close()
        }
    }

    @Test fun failedReadIsNotAnEmptyPage(): Unit = runBlocking {
        val first = page("Ready.")
        val request = PdfSpeechRequest("preview:failure", 1, 1, 2, first) { throw IOException("lost") }
        try {
            request.load(1)
            try {
                request.load(2)
                fail("Expected missing source")
            } catch (failure: IOException) {
                assertEquals("lost", failure.message)
            }
        } finally {
            request.close()
        }
    }

    @Test fun newerRequestCancelsPrefetchAndRejectsOldCallbacks(): Unit = runBlocking {
        val first = page("Same.")
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val old = PdfSpeechRequest("preview:same", 1, 1, 2, first) {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val next = PdfSpeechRequest(old.id, 1, 1, 1, first) { error("past end") }
        try {
            PdfSpeechBridge.take(PdfSpeechBridge.offer(old))
            old.load(1)
            withTimeout(3000) { started.await() }
            val stale = PdfSpeechBridge.offer(PdfSpeechRequest("preview:unused", 1, 1, 1, first) { null })
            val latest = PdfSpeechBridge.offer(next)
            assertNull(PdfSpeechBridge.take(stale))
            assertSame(next, PdfSpeechBridge.take(latest))
            withTimeout(3000) { cancelled.await() }
            PdfSpeechBridge.publish(old, 1, 1, first.text)
            PdfSpeechBridge.failed(old, "Old error")
            PdfSpeechBridge.clear(old)
            assertEquals(PdfSpeechStatus(next.id), PdfSpeechBridge.state.value)
            PdfSpeechBridge.publish(next, 1, 1, first.text)
            assertEquals(1, PdfSpeechBridge.state.value?.speaking?.sid)
        } finally {
            PdfSpeechBridge.clear(next)
            PdfSpeechBridge.clear(old)
        }
    }

    @Test fun seekCancelsLookaheadAndCloseCancelsDemandRead(): Unit = runBlocking {
        val ahead = CompletableDeferred<Unit>()
        val demand = CompletableDeferred<Unit>()
        val cancelled = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val request = PdfSpeechRequest("preview:seek", 4, 1, 10, page("Begin.")) {
            try {
                if (it == 5) ahead.complete(Unit) else demand.complete(Unit)
                awaitCancellation()
            } finally {
                cancelled.add(it)
            }
        }
        try {
            request.load(4)
            withTimeout(3000) { ahead.await() }
            val seeking = async { request.load(9) }
            withTimeout(3000) { demand.await() }
            assertEquals(listOf(5), cancelled.toList())
            request.close()
            withTimeout(3000) { seeking.join() }
            assertTrue(seeking.isCancelled)
            assertEquals(listOf(5, 9), cancelled.toList())
        } finally {
            request.close()
        }
    }

    @Test fun deniedServiceStartDoesNotReplaceAudibleRequest() {
        val first = page("Already speaking.")
        val old = PdfSpeechRequest("preview:1", 1, 1, 1, first) { null }
        val next = PdfSpeechRequest("preview:2", 1, 1, 1, first) { null }
        try {
            PdfSpeechBridge.take(PdfSpeechBridge.offer(old))
            PdfSpeechBridge.publish(old, 1, 1, first.text)
            val token = PdfSpeechBridge.offer(next)
            PdfSpeechBridge.discard(token)
            assertNull(PdfSpeechBridge.take(token))
            assertEquals(old.id, PdfSpeechBridge.state.value?.id)
            assertEquals(1, PdfSpeechBridge.state.value?.speaking?.sid)
        } finally {
            PdfSpeechBridge.clear(old)
            PdfSpeechBridge.clear(next)
        }
    }
}
