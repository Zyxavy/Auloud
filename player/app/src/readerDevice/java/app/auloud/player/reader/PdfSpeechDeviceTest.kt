package app.auloud.player.reader

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PdfSpeechPage
import app.auloud.player.playback.PdfSpeechRequest
import app.auloud.player.playback.PlaybackIntents
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

/** No imported book or chapter JSON. Assert actual service callbacks, not queued utterances. */
class PdfSpeechDeviceTest {
    private fun sheet(text: String): PdfSpeechPage = checkNotNull(
        PdfSpeechPage.from(PdfSelection(text.mapIndexed { index, ch ->
            PdfGlyph(ch.toString(), index * .01f, .1f, (index + 1) * .01f, .12f)
        }))
    )

    @Test
    fun selectedSentenceCrossesPageTwentyAndSkipsScan(): Unit = runBlocking {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val id = "preview:${UUID.randomUUID()}"
            val first = sheet("Skip the first sentence. Page twenty begins here.")
            val pages = java.util.concurrent.CopyOnWriteArrayList<Int>()
            val request = PdfSpeechRequest(id, 20, 2, 23, first) { page ->
                pages.add(page)
                when (page) {
                    21 -> sheet("Page twenty one.")
                    22 -> null
                    23 -> sheet("Last page.")
                    else -> error("Unexpected read of page $page")
                }
            }
            val token = PdfSpeechBridge.offer(request)
            try {
                val events = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(45_000) {
                        PdfSpeechBridge.state.dropWhile { it?.id != id }.takeWhile {
                            check(it?.error == null) { "Speech failed: ${it?.error}" }
                            it?.id == id
                        }.toList()
                    }
                }
                check(PlaybackIntents.startFromReader(context, PlaybackIntents.playPdf(context, token)))
                val actual = events.await().mapNotNull { it?.speaking }.map {
                    Triple(it.page, it.sid, it.text.substring(it.range))
                }
                check(actual == listOf(
                    Triple(20, 2, "Page twenty begins here."),
                    Triple(21, 1, "Page twenty one."),
                    Triple(23, 1, "Last page.")
                )) { "Unexpected speech sequence $actual" }
                check(pages.toList() == listOf(21, 22, 23)) { "Pages extracted: $pages" }
            } finally {
                PdfSpeechBridge.discard(token)
                PdfSpeechBridge.clear(request)
            }
        }
    }
}
