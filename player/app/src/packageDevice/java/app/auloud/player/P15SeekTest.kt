package app.auloud.player

import android.app.Instrumentation
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.OpusRenderersFactory
import app.auloud.player.playback.configureOpusSeek
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Test

@UnstableApi
class P15SeekTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    @Test
    fun onlyOggSeekPrerollChanges() {
        fun nanos(value: Long) = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(value).array()
        val header = "OpusHead".encodeToByteArray() + byteArrayOf(1, 1, 56, 1) + ByteArray(7)
        val data = listOf(header, nanos(6_500_000), nanos(80_000_000))
        val opus = Format.Builder().setSampleMimeType("audio/opus").setChannelCount(1)
            .setSampleRate(48_000).setInitializationData(data).build()
        for (container in listOf(null, "audio/ogg", "audio/webm")) {
            val codec = MediaFormat()
            data.forEachIndexed { index, bytes -> codec.setByteBuffer("csd-$index", ByteBuffer.wrap(bytes)) }
            configureOpusSeek(opus.buildUpon().setContainerMimeType(container).build(), codec)
            check(codec.getByteBuffer("csd-0") == ByteBuffer.wrap(header))
            check(codec.getByteBuffer("csd-1") == ByteBuffer.wrap(nanos(6_500_000)))
            val expected = if (container == "audio/webm") 80_000_000L else 0L
            check(codec.getByteBuffer("csd-2") == ByteBuffer.wrap(nanos(expected)))
            check(data[2].contentEquals(nanos(80_000_000)))
        }
    }

    @Test
    fun sentenceStarts() {
        check(context.packageName == "app.auloud.player.packbench")
        val diagnose = InstrumentationRegistry.getArguments().getString("diagnose") == "true"
        val names = if (diagnose) listOf("chapter.ogg") else listOf("chapter.mp3", "chapter.ogg")
        val files = names.map { File(context.filesDir, "p15/$it") }
        files.forEach { check(it.isFile) { "Missing $it" } }
        var failures = 0
        for (pair in 1..5) {
            for (file in if (pair % 2 == 1) files else files.reversed()) {
                val readings = LinkedBlockingQueue<Reading>()
                val probe = if (diagnose) Probe() else null
                val factory = object : OpusRenderersFactory(context) {
                    override fun buildAudioSink(context: Context, floats: Boolean, params: Boolean): AudioSink =
                        MarkerSink(checkNotNull(super.buildAudioSink(context, floats, params)), readings, probe)
                }
                lateinit var player: ExoPlayer
                runner.runOnMainSync { player = ExoPlayer.Builder(context, factory).build() }
                try {
                    runner.runOnMainSync {
                        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                        player.prepare()
                        player.play()
                    }
                    if (probe != null) {
                        diagnoseOpus(player, probe, readings)
                        return
                    }
                    fun read(second: Int) = checkNotNull(readings.poll(15, TimeUnit.SECONDS)) {
                        "No PCM for ${file.name} at $second s"
                    }
                    // Anchor the renderer timestamp offset before the first seek.
                    val origin = read(0).ptsUs
                    for (second in (60..1740 step 60).toList() + 1794) {
                        runner.runOnMainSync { player.seekTo(second * 1000L) }
                        val reading = read(second)
                        val delta = reading.ptsUs - origin - second * 1_000_000L
                        val error = reading.errorMs
                        val pass = abs(delta) <= 50_000 && error != null && abs(error) <= 50
                        if (!pass) failures++
                        Log.i("P15Seek", "pair=$pair file=${file.name} targetMs=${second * 1000} " +
                            "errorMs=$error firstPtsDeltaUs=$delta pass=$pass")
                    }
                } finally {
                    runner.runOnMainSync { player.release() }
                }
            }
        }
        check(failures == 0) { "$failures seeks missed the marker or exceeded 50 ms. See P15Seek." }
    }

    private fun diagnoseOpus(player: ExoPlayer, probe: Probe, readings: LinkedBlockingQueue<Reading>) {
        var originUs = 0L
        fun capture(targetMs: Long, offsetMs: Long) {
            val requestedMs = targetMs + offsetMs
            if (requestedMs != 0L) {
                runner.runOnMainSync {
                    probe.requestedMs = requestedMs
                    player.seekTo(requestedMs)
                }
            }
            val reading = checkNotNull(readings.poll(15, TimeUnit.SECONDS)) { "No PCM at $requestedMs ms" }
            check(reading.requestedMs == requestedMs) { "Stale PCM at $requestedMs ms" }
            if (requestedMs == 0L) originUs = reading.ptsUs
            val delta = reading.ptsUs - originUs - requestedMs * 1000
            runner.sendStatus(0, Bundle().apply {
                putString(Instrumentation.REPORT_KEY_STREAMRESULT,
                    "\nP15_DIAG targetMs=$targetMs offsetMs=$offsetMs requestedMs=$requestedMs " +
                        "firstPtsDeltaUs=$delta ${reading.bins}\n")
            })
        }
        capture(0, 0)
        // Keep successive seeks far apart so nearby offsets cannot reuse buffered audio.
        for (offset in listOf(0L, -80L, -160L, -300L)) {
            for (target in listOf(60_000L, 900_000L, 1_794_000L)) capture(target, offset)
        }
    }

    private class Probe {
        @Volatile var requestedMs = 0L
        val peaks = IntArray(50)
        val hits = IntArray(50)
    }

    private data class Reading(
        val ptsUs: Long, val errorMs: Double?, val requestedMs: Long = 0L, val bins: String = ""
    )

    private class MarkerSink(sink: AudioSink, val readings: LinkedBlockingQueue<Reading>, val probe: Probe?) :
        ForwardingAudioSink(sink) {
        private var flushedMs = 0L
        private lateinit var format: Format
        private var ptsUs = 0L
        private var frames = 0
        private var lastHit = 0
        private var hits = 0

        override fun configure(input: Format, bufferSize: Int, channels: IntArray?) {
            check(input.pcmEncoding == C.ENCODING_PCM_16BIT)
            format = input
            super.configure(input, bufferSize, channels)
        }

        override fun flush() {
            super.flush()
            if (probe != null) {
                flushedMs = probe.requestedMs
                probe.peaks.fill(0)
                probe.hits.fill(0)
            }
            frames = 0
            lastHit = 0
            hits = 0
        }

        override fun handleBuffer(buffer: ByteBuffer, timeUs: Long, count: Int): Boolean {
            val rate = format.sampleRate
            val limit = if (probe == null) rate / 5 else rate / 2
            if (frames >= limit) return super.handleBuffer(buffer, timeUs, count)
            val pcm = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val consumed = super.handleBuffer(buffer, timeUs, count)
            // A partial write retries the same buffer. Count only frames accepted this time.
            if (frames == 0) ptsUs = timeUs
            while (pcm.position() < buffer.position() && frames < limit) {
                val amplitude = abs(pcm.getShort(pcm.position()).toInt())
                if (probe != null) {
                    val bin = frames * 100 / rate
                    probe.peaks[bin] = maxOf(probe.peaks[bin], amplitude)
                    if (amplitude > 4000) probe.hits[bin]++
                }
                frames++
                if (amplitude > 4000) {
                    lastHit = frames
                    hits++
                }
                pcm.position(pcm.position() + format.channelCount * 2)
            }
            if (frames == limit && probe != null) {
                val bins = "sampleRate=$rate channels=${format.channelCount} binMs=10 " +
                    "peaks=${probe.peaks.joinToString(",")} hits=${probe.hits.joinToString(",")}"
                readings.add(Reading(ptsUs, null, flushedMs, bins))
            } else if (frames == limit) {
                // bench_p15.py puts 100 ms of tone before silence. Late seeks shorten the tone.
                val error = if (hits >= rate / 50) 100.0 - lastHit * 1000.0 / rate else null
                readings.add(Reading(ptsUs, error))
            }
            return consumed
        }
    }
}
