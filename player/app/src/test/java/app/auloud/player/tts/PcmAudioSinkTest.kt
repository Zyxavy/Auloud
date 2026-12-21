package app.auloud.player.tts

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmAudioSinkTest {

    @Test
    fun alignToFrameBytesFloorsOddAndNegativeValues() {
        assertEquals(0, Pcm16.alignToFrameBytes(-4))
        assertEquals(0, Pcm16.alignToFrameBytes(0))
        assertEquals(0, Pcm16.alignToFrameBytes(1))
        assertEquals(2, Pcm16.alignToFrameBytes(2))
        assertEquals(2, Pcm16.alignToFrameBytes(3))
        assertEquals(1024, Pcm16.alignToFrameBytes(1025))
    }

    @Test
    fun msToFramesAndBytesScaleAndRoundDeterministically() {
        assertEquals(0L, Pcm16.msToFrames(0L, 24_000))
        assertEquals(0L, Pcm16.msToFrames(-50L, 24_000))
        assertEquals(0L, Pcm16.msToFrames(100L, 0))
        assertEquals(24_000L, Pcm16.msToFrames(1_000L, 24_000))
        assertEquals(48_000, Pcm16.msToBytes(1_000L, 24_000))
        assertEquals(2_205L, Pcm16.msToFrames(100L, 22_050))
        assertEquals(4_410, Pcm16.msToBytes(100L, 22_050))
        // Tiny positive duration still yields at least one frame.
        assertEquals(1L, Pcm16.msToFrames(1L, 100))
        assertEquals(2, Pcm16.msToBytes(1L, 100))
    }

    @Test
    fun encodeMono16LeScalesClampsAndZerosNonFiniteSamples() {
        val input = floatArrayOf(
            0.0f,
            1.0f,
            -1.0f,
            2.5f,
            -2.5f,
            0.5f,
            Float.NaN,
            Float.POSITIVE_INFINITY,
            Float.NEGATIVE_INFINITY,
        )
        val bytes = Pcm16.encodeMono16Le(input, srcOffset = 0, frameCount = input.size, gain = 1.0f)
        val shorts = decodeLe16(bytes)
        assertArrayEquals(
            shortArrayOf(0, 32767, -32767, 32767, -32768, 16383, 0, 0, 0),
            shorts,
        )
    }

    @Test
    fun encodeMono16LeRespectsGainSliceAndMute() {
        val input = floatArrayOf(0.25f, 1.0f, -0.5f, 0.75f)
        val halfGain = Pcm16.encodeMono16Le(input, srcOffset = 1, frameCount = 2, gain = 0.5f)
        assertArrayEquals(shortArrayOf(16383, -8191), decodeLe16(halfGain))

        val muted = Pcm16.encodeMono16Le(input, srcOffset = 0, frameCount = input.size, gain = 0.0f)
        assertArrayEquals(shortArrayOf(0, 0, 0, 0), decodeLe16(muted))
    }

    private fun decodeLe16(bytes: ByteArray): ShortArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / PCM16_BYTES_PER_FRAME) { buf.short }
    }
}
