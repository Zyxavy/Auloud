package app.auloud.player.tts

import android.content.Intent
import android.media.AudioManager
import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.StreamChapterInput
import app.auloud.player.playback.StreamNavigator
import app.auloud.player.playback.StreamPlayer
import app.auloud.player.playback.StreamPlayerCallbacks
import org.junit.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@UnstableApi
class StreamInterruptionTest {
    @Test(timeout = 90_000)
    fun transientLossResumesButUnplugStaysPaused() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.auloud.player.streambench")
        val voice = "piper:en_US-lessac-medium"
        val packs = ModelPacks.scan(listOf(File(context.filesDir, "voices/piper")))
        val driver = checkNotNull(neuralStreamDriver(packs, voice, voice, muted = true))
        val events = LinkedBlockingQueue<Int>()
        val callbacks = object : StreamPlayerCallbacks {
            override fun onChapterDone() = events.put(0)
            override fun onStreamFailed(failure: StreamFailure) = events.put(-1)
            override fun onSidChanged(sid: Int) = events.put(sid)
        }
        val navigator = object : StreamNavigator {
            override fun onNextChapter() = error("Unexpected navigation")
            override fun onPreviousChapter() = error("Unexpected navigation")
        }
        val role = TtsRole.Narrator
        val chapter = StreamChapterInput(
            sentences = listOf(
                StreamSentence(1, "The little ferry was still on the other side of the river.", role),
                StreamSentence(2, "A sailor waved.", role)
            ),
            startSid = 1,
            voiceNames = mapOf(role to voice),
            speeds = emptyMap(),
            volumes = emptyMap(),
            pausesAfterSid = emptyMap(),
            title = "Ferry",
            bookTitle = "Trip"
        )
        lateinit var player: StreamPlayer
        fun expect(sid: Int) {
            val actual = events.poll(20, TimeUnit.SECONDS)
            check(actual == sid) { "Expected $sid, received $actual" }
        }
        instrumentation.runOnMainSync { player = StreamPlayer(context, driver, navigator, callbacks) }
        try {
            instrumentation.runOnMainSync {
                check(player.load(chapter))
                player.play()
                // Main has not processed any posted start callback yet.
                check(player.holdsWakeLock)
                player.pause()
                check(!player.holdsWakeLock)
                player.play()
                player.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                check(!player.isSpeaking && !player.holdsWakeLock)
                player.play()
            }
            expect(1)
            instrumentation.runOnMainSync {
                player.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                check(!player.isSpeaking && !player.holdsWakeLock)
                player.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                check(player.isSpeaking && player.holdsWakeLock)
            }
            expect(1)
            instrumentation.runOnMainSync {
                player.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                player.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                check(!player.isSpeaking && !player.holdsWakeLock)
                player.play()
                check(player.isSpeaking && player.holdsWakeLock)
                player.noisyReceiver.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                player.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                check(!player.isSpeaking && !player.holdsWakeLock)
            }
            check(events.poll(500, TimeUnit.MILLISECONDS) == null)
            instrumentation.runOnMainSync {
                player.play()
                player.stepSentence(1)
            }
            expect(2)
            expect(0)
            check(!player.holdsWakeLock)
        } finally {
            instrumentation.runOnMainSync { player.release() }
        }
        check(!driver.isReady)
    }
}
