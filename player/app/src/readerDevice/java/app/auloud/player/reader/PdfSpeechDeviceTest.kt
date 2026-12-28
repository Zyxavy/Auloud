package app.auloud.player.reader

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.PdfSpeechBridge
import app.auloud.player.playback.PdfSpeechPage
import app.auloud.player.playback.PdfSpeechRequest
import app.auloud.player.playback.PlaybackIntents
import app.auloud.player.playback.PlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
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
                withTimeout(15_000) { PdfSpeechBridge.state.first { it?.speaking?.page == 20 } }
                scenario.moveToState(Lifecycle.State.CREATED)
                withTimeout(15_000) { PdfSpeechBridge.state.first { it?.speaking?.page == 21 } }
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.recreate()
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

    @Test
    fun pauseSeekAndResumeThroughMediaSession(): Unit = runBlocking {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val id = "preview:${UUID.randomUUID()}"
            val first = sheet("The keeper walks along the harbor to the lighthouse. Last sentence.")
            val request = PdfSpeechRequest(id, 1, 1, 1, first) { error("past end") }
            val controller = PlaybackController(context, kotlinx.coroutines.CoroutineScope(coroutineContext + Dispatchers.Main))
            val token = PdfSpeechBridge.offer(request)
            try {
                withTimeout(30_000) {
                    withContext(Dispatchers.Main) { controller.connect() }
                    controller.state.first { it.isConnected }
                    check(PlaybackIntents.startFromReader(context, PlaybackIntents.playPdf(context, token)))
                    PdfSpeechBridge.state.first { it?.id == id && it.speaking?.sid == 1 }
                    controller.state.first { it.isPlaying }
                    withContext(Dispatchers.Main) { controller.pause() }
                    controller.state.first { !it.isPlaying }
                    withContext(Dispatchers.Main) { controller.seekToSentence(1) }
                    delay(500)
                    check(PdfSpeechBridge.state.value?.speaking?.sid == 1)
                    withContext(Dispatchers.Main) { controller.play() }
                    PdfSpeechBridge.state.first { it?.speaking?.sid == 2 }
                    PdfSpeechBridge.state.first { it == null }
                }
            } finally {
                withContext(Dispatchers.Main) { controller.release() }
                PdfSpeechBridge.discard(token)
                PdfSpeechBridge.clear(request)
            }
        }
    }
}
