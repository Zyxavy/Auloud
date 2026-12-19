package app.auloud.player.render

import android.media.MediaPlayer
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.Manifest
import app.auloud.player.ingest.SPEAKER_NARRATOR
import app.auloud.player.tts.CachedSpeechEngine
import app.auloud.player.tts.SqliteSpeechCache
import app.auloud.player.tts.SynthesizedAudio
import app.auloud.player.tts.TtsEngine
import app.auloud.player.tts.TtsVoice
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real persistent-cache to AAC export evidence for the P6 speechbench build. */
class SpeechExportTest {
    private class CountingEngine(private val delegate: TtsEngine) : TtsEngine by delegate {
        var syntheses = 0
            private set
        override suspend fun synthesize(text: String, voice: TtsVoice, speed: Float): SynthesizedAudio {
            syntheses++
            return delegate.synthesize(text, voice, speed)
        }
    }

    @Test(timeout = 180_000)
    fun freshCachedEngineRendersRealAacBundleWithCachedSpeechAndAlignedTimings() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.auloud.player.speechbench")
        val bundleDir = File(context.filesDir, "p6-export")
        val spoolDir = File(context.cacheDir, "p6-export-empty-spool")
        bundleDir.deleteRecursively()
        spoolDir.deleteRecursively()
        check(File(bundleDir, "audio").mkdirs())
        check(File(bundleDir, "text").mkdirs())
        check(spoolDir.mkdirs())

        val chapter = BeepSelfCheck.buildChapter()
        val delegate = CountingEngine(BeepTtsEngine())
        val dbFile = File(context.filesDir, "p6-export-speech.sqlite")
        dbFile.delete()
        val bookId = "p6-export-cache-book"
        val identity = "${BeepTtsEngine.VERSION}:synthetic-beep"
        SqliteSpeechCache(dbFile).use { cache ->
            val priming = CachedSpeechEngine(delegate, cache, bookId, identity)
            for (sentence in chapter.sentencesInOrder()) {
                val id = if (sentence.speaker == SPEAKER_NARRATOR) BeepTtsEngine.NARRATOR_VOICE_ID
                    else BeepTtsEngine.DIALOGUE_VOICE_ID
                priming.synthesize(sentence.text, delegate.voices().single { it.id == id }, 1f)
            }
        }
        val primedSynthesisCount = delegate.syntheses
        assertEquals(chapter.sentencesInOrder().size, primedSynthesisCount)

        val cache = SqliteSpeechCache(dbFile)
        try {
            // New wrapper and empty spool are the point of this integration check.
            val audioFile = File(bundleDir, BeepSelfCheck.CHAPTER_AUDIO_PATH)
            val result = BeepSelfCheck.run(
                spoolDir = spoolDir.absolutePath,
                spoolIo = JavaFileSpoolIo(),
                readSpoolBytes = { File(spoolDir, it).readBytes() },
                encoder = AndroidAudioEncoder(chapterNumber = 1, finalPath = audioFile.absolutePath),
                isDebugBuild = app.auloud.player.BuildConfig.DEBUG,
                bundleDirPath = bundleDir.absolutePath,
                engine = CachedSpeechEngine(delegate, cache, bookId, identity)
            )
            assertEquals(primedSynthesisCount, delegate.syntheses)
            val assembled = (result as? BeepSelfCheck.Outcome.Success)?.bundle
                ?: error("Export failed: $result")
            assertTrue(assembled.validationErrors.toString(), assembled.validationErrors.isEmpty())
            File(bundleDir, BeepSelfCheck.CHAPTER_TEXT_PATH).writeText(assembled.chapterJson)
            File(bundleDir, "manifest.json").writeText(
                BundleParser.json.encodeToString(Manifest.serializer(), assembled.manifest)
            )
            assertTrue("M4A missing or empty", audioFile.isFile && audioFile.length() > 0L)

            // Each single-sentence paragraph has a 500 ms trailing pause.
            assertEquals(0, assembled.timings.first().startMs)
            assertEquals(BeepTtsEngine.BEEP_MS, assembled.timings.first().endMs)
            assertEquals(1000, assembled.timings[1].startMs)
            assertEquals(1500, assembled.timings[1].endMs)
            assertEquals(4000, assembled.durationMs)

            val player = MediaPlayer()
            try {
                val ready = CountDownLatch(1)
                var error: Throwable? = null
                player.setOnPreparedListener { ready.countDown() }
                player.setOnErrorListener { _, what, extra ->
                    error = AssertionError("M4A decoder error $what/$extra")
                    ready.countDown()
                    true
                }
                player.setVolume(0f, 0f)
                player.setDataSource(audioFile.absolutePath)
                player.prepareAsync()
                assertTrue("M4A prepare timeout", ready.await(10, TimeUnit.SECONDS))
                error?.let { throw it }
                assertEquals(assembled.durationMs.toDouble(), player.duration.toDouble(), 50.0)
                val seekDone = CountDownLatch(1)
                player.setOnSeekCompleteListener { seekDone.countDown() }
                val targetMs = assembled.timings.last().startMs
                player.seekTo(targetMs)
                assertTrue("seek timeout", seekDone.await(5, TimeUnit.SECONDS))
                assertTrue("decoder position ${player.currentPosition}ms != sentence time ${targetMs}ms",
                    kotlin.math.abs(player.currentPosition - targetMs) <= 100)
            } finally {
                player.release()
            }
        } finally {
            cache.close()
        }
    }
}
