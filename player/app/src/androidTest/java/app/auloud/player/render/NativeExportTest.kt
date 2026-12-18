package app.auloud.player.render

import android.media.MediaPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.BuildConfig
import app.auloud.player.bundle.BundleParser
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeExportTest {

    @Test
    fun nativeAacExport_writesPullableBundle_andSeeksToLaterSentence() = runBlocking {
        assumeTrue("requires the native debug build", BuildConfig.NATIVE_AUDIO && BuildConfig.DEBUG)
        assertTrue("native audio library is unavailable", NativeSentence.available)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bundleDir = File(context.filesDir, "phase3")
        val spoolDir = File(context.filesDir, "phase3-spool")
        val audioDir = File(bundleDir, "audio")
        val textDir = File(bundleDir, "text")
        check(spoolDir.mkdirs() || spoolDir.isDirectory)
        check(audioDir.mkdirs() || audioDir.isDirectory)
        check(textDir.mkdirs() || textDir.isDirectory)

        val chapterPath = File(bundleDir, BeepSelfCheck.CHAPTER_AUDIO_PATH)
        suspend fun render(read: (String) -> ByteArray) = BeepSelfCheck.run(
            spoolDir = spoolDir.absolutePath,
            spoolIo = JavaFileSpoolIo(),
            readSpoolBytes = read,
            encoder = AndroidAudioEncoder(
                chapterNumber = BeepSelfCheck.CHAPTER_NUMBER,
                finalPath = chapterPath.absolutePath
            ),
            isDebugBuild = BuildConfig.DEBUG,
            sentenceCount = 4,
            bundleDirPath = bundleDir.absolutePath
        )
        var reads = 0
        val interrupted = render { name ->
            if (++reads == 6) throw IOException("interrupt after the first encoded sentence")
            File(spoolDir, name).readBytes()
        }
        assertTrue(interrupted is BeepSelfCheck.Outcome.Failure)
        assertEquals(6, reads)
        assertTrue(!File(EncoderFiles.tmpPathFor(chapterPath.absolutePath)).exists())
        fun cachedFiles() = spoolDir.listFiles()!!.filter { it.extension == "pcm" }
            .associate { it.name to it.lastModified() }
        val cached = cachedFiles()
        assertEquals(4, cached.size)
        val outcome = render { name -> File(spoolDir, name).readBytes() }
        assertEquals(cached, cachedFiles())
        val result = (outcome as? BeepSelfCheck.Outcome.Success)
            ?: throw AssertionError("beep AAC export failed: ${(outcome as? BeepSelfCheck.Outcome.Failure)?.reason}")
        assertTrue("bundle validation: ${result.bundle.validationErrors}", result.bundle.validationErrors.isEmpty())

        File(bundleDir, "manifest.json").writeText(
            BundleParser.json.encodeToString(
                app.auloud.player.bundle.Manifest.serializer(),
                result.bundle.manifest
            ),
            Charsets.UTF_8
        )
        File(bundleDir, BeepSelfCheck.CHAPTER_TEXT_PATH).writeText(result.bundle.chapterJson, Charsets.UTF_8)
        assertTrue("M4A export missing or empty", chapterPath.isFile && chapterPath.length() > 0L)

        val targetSentence = result.bundle.timings.last()
        val player = MediaPlayer()
        try {
            val prepared = CountDownLatch(1)
            var prepareError: Throwable? = null
            player.setOnPreparedListener { prepared.countDown() }
            player.setOnErrorListener { _, what, extra ->
                prepareError = AssertionError("MediaPlayer error what=$what extra=$extra")
                prepared.countDown()
                true
            }
            player.setVolume(0f, 0f)
            player.setDataSource(chapterPath.absolutePath)
            player.prepareAsync()
            assertTrue("M4A decoder preparation timed out", prepared.await(10, TimeUnit.SECONDS))
            prepareError?.let { throw it }
            assertEquals("M4A duration", result.bundle.durationMs.toDouble(), player.duration.toDouble(), 50.0)

            val seekMs = targetSentence.startMs
            assertTrue("later sentence seek must be after the first", seekMs > result.bundle.timings.first().startMs)
            val sought = CountDownLatch(1)
            player.setOnSeekCompleteListener { sought.countDown() }
            player.seekTo(seekMs)
            assertTrue("M4A seek timed out", sought.await(5, TimeUnit.SECONDS))
            assertTrue(
                "decoder did not reach sentence ${targetSentence.sid} at ${seekMs}ms " +
                    "(position ${player.currentPosition}ms)",
                kotlin.math.abs(player.currentPosition - seekMs) <= 100
            )
        } finally {
            player.release()
        }

        assertEquals(4, result.bundle.timings.size)
    }
}
