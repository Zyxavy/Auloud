package app.auloud.player.playback

import app.auloud.player.tts.StreamSentence
import app.auloud.player.tts.TtsRole
import org.junit.Assert.assertEquals
import org.junit.Test

class FirstIndexBySidTest {
    @Test
    fun firstOccurrenceWinsForDuplicateSids() {
        val s = listOf(5, 7, 5, 9).map { StreamSentence(it, "t", TtsRole.Narrator) }
        assertEquals(mapOf(5 to 0, 7 to 1, 9 to 3), firstIndexBySid(s))
    }
}
