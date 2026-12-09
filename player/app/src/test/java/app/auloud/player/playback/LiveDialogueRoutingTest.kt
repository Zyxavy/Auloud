package app.auloud.player.playback

import app.auloud.player.bundle.Block
import app.auloud.player.bundle.Sentence
import app.auloud.player.tts.LiveDialogueVoices
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveDialogueRoutingTest {
    private val settings = LiveDialogueVoices(true, "system:one", "system:two")
    private val installed = setOf("one", "two", "dialogue")

    @Test
    fun adjacentTagsRouteAllSentencesInTheSameQuote() {
        val chapter = listOf(
            paragraph(dialogue(1, "“Wait. "), dialogue(2, "I’ll come too,” "), narration(3, "she said.")),
            paragraph(narration(4, "He replied, "), dialogue(5, "\"All right.\"")),
        )

        assertEquals(mapOf(1 to "two", 2 to "two", 5 to "one"), route(chapter))
        assertEquals(emptyMap<Int, String>(), route(chapter, settings.copy(enabled = false)))
    }

    @Test
    fun missingOrConflictingEvidenceAndUnavailableVoicesKeepDialogue() {
        val chapter = listOf(
            paragraph(dialogue(1, "“Maybe.”"), dialogue(2, "“Yes,”"), narration(3, "he said.")),
            paragraph(narration(4, "He asked,"), dialogue(5, "“Really?”"), narration(6, "she replied.")),
            paragraph(dialogue(7, "“Sure.”"), narration(8, "She said nothing.")),
            paragraph(dialogue(9, "“I’m certain.”")),
            paragraph(narration(10, "she said.")),
        )

        assertEquals(mapOf(2 to "one"), route(chapter))
        assertEquals(emptyMap<Int, String>(), liveDialogueOverrides(chapter, settings, setOf("two"), "dialogue"))
        assertEquals(emptyMap<Int, String>(), route(chapter, settings.copy(maleVoiceId = "piper:one")))
    }

    private fun route(chapter: List<Block>, voices: LiveDialogueVoices = settings) =
        liveDialogueOverrides(chapter, voices, installed, "dialogue")

    private fun paragraph(vararg sentences: Sentence) = Block(1, "para", sentences = sentences.toList())
    private fun dialogue(sid: Int, text: String) = Sentence(sid, "dialogue", text = text)
    private fun narration(sid: Int, text: String) = Sentence(sid, "narrator", text = text)
}
