package app.auloud.player.render

import org.junit.Assert.assertEquals
import org.junit.Test

class RenderNotificationsTest {

    @Test
    fun progressText_withSentences() {
        assertEquals(
            "Chapter 2 (1/5 chapters, sentence 3/40)",
            RenderNotifications.progressText("Chapter 2", 1, 5, 3, 40)
        )
    }

    @Test
    fun progressText_withoutSentenceCount_omitsSentencePart() {
        assertEquals(
            "Chapter 2 (0/5 chapters)",
            RenderNotifications.progressText("Chapter 2", 0, 5, 7, 0)
        )
    }
}
