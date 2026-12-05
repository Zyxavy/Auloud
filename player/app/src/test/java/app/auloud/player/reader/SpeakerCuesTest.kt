package app.auloud.player.reader

import app.auloud.player.bundle.Block
import app.auloud.player.bundle.Sentence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerCuesTest {
    private fun block(id: Int, vararg speakers: String) = Block(
        id = id,
        type = "para",
        sentences = speakers.mapIndexed { i, s -> Sentence(sid = id * 10 + i, speaker = s, text = "x") }
    )

    @Test
    fun narratorAndDialogueHaveNoCue() {
        assertNull(cueName("narrator"))
        assertNull(cueName("dialogue"))
    }

    @Test
    fun namedSpeakerIsUppercased() {
        assertEquals("ANA", cueName("Ana"))
    }

    @Test
    fun blockCueIsFirstNamedSpeaker() {
        assertEquals("ANA", blockCue(block(1, "narrator", "Ana", "Bo")))
        assertNull(blockCue(block(2, "narrator", "dialogue")))
    }

    @Test
    fun chapterCues() {
        assertFalse(chapterHasCues(listOf(block(1, "narrator"), block(2, "dialogue"))))
        assertTrue(chapterHasCues(listOf(block(1, "narrator"), block(2, "Ana"))))
    }
}
