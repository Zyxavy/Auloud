package app.auloud.player.playback

import app.auloud.player.render.ChapterMediaEntry
import app.auloud.player.render.ChapterMediaMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * ST4: chapter routing plus stream save validation on plain JVM.
 *
 * Expected values are literals from the fixture, not from the code.
 */
class StreamRouteTest {

    // Chapters 0 and 2 rendered, chapter 1 unrendered.
    private val rendered = listOf(true, false, true)

    @Test
    fun explicitSentenceUsesRequestedOffsetAndSparsePlaylistIndex() {
        val map = ChapterMediaMap(listOf(ChapterMediaEntry(2, 3, 0)), chapterCount = 3)
        assertEquals(StartPosition(0, 900L), ChapterPlayRequest(2, 3, 900L).renderedStart(map))
        assertNull(ChapterPlayRequest(2, null, null).renderedStart(map))
        assertNull(ChapterPlayRequest(1, 3, null).renderedStart(map))
        assertEquals(3, ChapterPlayRequest(1, 3, null).streamSid(1, 4))
        assertEquals(4, ChapterPlayRequest(1, null, null).streamSid(1, 4))
        assertNull(ChapterPlayRequest(2, null, null).streamSid(1, 4))
    }

    @Test
    fun targetMatrix() {
        assertEquals(StreamRoute.Target.Rendered, StreamRoute.targetFor(true))
        assertEquals(StreamRoute.Target.Streamed, StreamRoute.targetFor(false))
    }

    @Test
    fun advance_stopsAtEveryChapter() {
        assertEquals(
            StreamRoute.Advance(1, StreamRoute.Target.Streamed),
            StreamRoute.advance(0, rendered, 1),
        )
        assertEquals(
            StreamRoute.Advance(2, StreamRoute.Target.Rendered),
            StreamRoute.advance(1, rendered, 1),
        )
        assertEquals(
            StreamRoute.Advance(0, StreamRoute.Target.Rendered),
            StreamRoute.advance(1, rendered, -1),
        )
    }

    @Test
    fun advancePastEndsIsNull() {
        assertNull(StreamRoute.advance(2, rendered, 1))
        assertNull(StreamRoute.advance(0, rendered, -1))
    }

    @Test
    fun streamSaveNeedsBookChapterAndPositiveSid() {
        assertEquals(
            StreamRoute.StreamSave("book", 1, 7),
            StreamRoute.streamSaveOrNull("book", 1, 7),
        )
        assertNull(StreamRoute.streamSaveOrNull(null, 1, 7))
        assertNull(StreamRoute.streamSaveOrNull("  ", 1, 7))
        assertNull(StreamRoute.streamSaveOrNull("book", -1, 7))
        assertNull(StreamRoute.streamSaveOrNull("book", 1, null))
        assertNull(StreamRoute.streamSaveOrNull("book", 1, 0))
    }

    @Test
    fun sameChapterRequestResumesAttachedStream() {
        assertEquals(
            true,
            StreamRoute.resumesAttachedStream("book", 2, "book", 2, true),
        )
        // Different chapter, different book, no player yet, or no stream:
        // the request is a real jump, not a resume.
        assertEquals(
            false,
            StreamRoute.resumesAttachedStream("book", 1, "book", 2, true),
        )
        assertEquals(
            false,
            StreamRoute.resumesAttachedStream("book", 2, "other", 2, true),
        )
        assertEquals(
            false,
            StreamRoute.resumesAttachedStream("book", 2, "book", 2, false),
        )
        assertEquals(
            false,
            StreamRoute.resumesAttachedStream("book", 2, null, -1, true),
        )
    }

    @Test
    fun systemVoiceNameStripsNamespace() {
        assertEquals("en-us-x-sfg#female", StreamRoute.systemVoiceNameOrNull("system:en-us-x-sfg#female"))
        assertNull(StreamRoute.systemVoiceNameOrNull("piper:en_US-lessac-low"))
        assertNull(StreamRoute.systemVoiceNameOrNull("system:"))
        assertNull(StreamRoute.systemVoiceNameOrNull("nosuchprefix"))
    }

    @Test
    fun streamVoiceNameOrDefault_blankFallsBackNonSystemRefuses() {
        assertEquals("en-default", StreamRoute.streamVoiceNameOrDefault("", "en-default"))
        assertEquals("en-default", StreamRoute.streamVoiceNameOrDefault("  ", "en-default"))
        assertNull(StreamRoute.streamVoiceNameOrDefault("", null))
        assertNull(StreamRoute.streamVoiceNameOrDefault("", ""))
        assertEquals("en-picked", StreamRoute.streamVoiceNameOrDefault("system:en-picked", "en-default"))
        assertNull(StreamRoute.streamVoiceNameOrDefault("piper:en-low", "en-default"))
    }
}
