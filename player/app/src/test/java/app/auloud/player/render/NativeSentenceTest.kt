package app.auloud.player.render

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class NativeSentenceTest {

    @Test
    fun nativeProcessing_matchesKotlinAcrossSampleRatesAndLevels() {
        val cases = listOf(
            intArrayOf(24_000, 6), // same rate
            intArrayOf(16_000, 5), // upsample
            intArrayOf(48_000, 9), // downsample
            intArrayOf(22_050, 7)
        )
        for ((rate, count) in cases) {
            val source = FloatArray(count) { i ->
                when (i % 4) {
                    0 -> -0.75f
                    1 -> 0.25f
                    2 -> 0.5f
                    else -> -0.125f
                }
            }
            val pcm = SpoolPcm.encodeFloatToPcm16(source)
            val decoded = SpoolPcm.decodePcm16(pcm)
            val expectedResampled = AssemblyMath.resampleMono(decoded, rate)
            val output = FloatArray(expectedResampled.size)
            val gain = 1.25
            val cap = 0.6
            val afterGain = FloatArray(expectedResampled.size) {
                (expectedResampled[it].toDouble() * gain).toFloat()
            }
            val peakBeforeCap = afterGain.maxOf { kotlin.math.abs(it.toDouble()) }
            val capGain = minOf(1.0, cap / peakBeforeCap)
            val expected = FloatArray(expectedResampled.size) { i ->
                (afterGain[i].toDouble() * capGain).toFloat()
            }

            val peak = NativeSentence.process(pcm, expected.size, gain, capGain, output)

            assertEquals(expected.size, AssemblyMath.resampledLength(count, rate))
            assertArrayEquals(expected, output, 0f)
            assertEquals(expected.maxOf { kotlin.math.abs(it) }, peak, 1e-6f)
        }
    }

    @Test
    fun peakOnlyAndEdgeSignalsMatchKotlin() {
        val signals = listOf(
            Triple(FloatArray(4) { 1f }, 24_000, 1.0),
            Triple(floatArrayOf(-1f, 0f, 0.25f), 48_000, 1.0),
            Triple(FloatArray(5), 16_000, 1.0),
            Triple(floatArrayOf(-0.5f), 16_000, 1.7)
        )
        for ((signal, rate, gain) in signals) {
            val pcm = SpoolPcm.encodeFloatToPcm16(signal)
            val expectedSamples = AssemblyMath.resampleMono(SpoolPcm.decodePcm16(pcm), rate)
                .map { (it.toDouble() * gain).toFloat() }
                .toFloatArray()
            val expectedPeak = expectedSamples.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
            val measuredPeak = NativeSentence.process(pcm, expectedSamples.size, gain, 1.0, null)
            assertEquals(expectedPeak, measuredPeak, 1e-6f)

            val output = FloatArray(expectedSamples.size)
            NativeSentence.process(pcm, expectedSamples.size, gain, 1.0, output)
            assertArrayEquals(expectedSamples, output, 0f)
        }
    }

    @Test
    fun invalidArgumentsAreRejected() {
        val pcm = byteArrayOf(0, -128, -1, 127)
        val output = FloatArray(2)
        val peak = NativeSentence.process(pcm, 2, 1.0, 1.0, output)
        assertArrayEquals(SpoolPcm.decodePcm16(pcm), output, 0f)
        assertEquals(peak, NativeSentence.process(pcm, 2, 1.0, 1.0, null), 0f)

        assertThrows(IllegalArgumentException::class.java) { NativeSentence.process(pcm, -1, 1.0, 1.0, null) }
        assertThrows(IllegalArgumentException::class.java) { NativeSentence.process(byteArrayOf(1), 1, 1.0, 1.0, null) }
        assertThrows(IllegalArgumentException::class.java) { NativeSentence.process(pcm, 2, Double.NaN, 1.0, null) }
        assertThrows(IllegalArgumentException::class.java) { NativeSentence.process(pcm, 2, 1.0, 0.0, null) }
        assertThrows(IllegalArgumentException::class.java) { NativeSentence.process(pcm, 2, 1.0, 1.0, FloatArray(1)) }
    }

    @Before
    fun requireNativeForOptedInRun() {
        val enabled = java.lang.Boolean.getBoolean("auloud.testNativeAudio")
        assumeTrue("JNI audio parity is opt-in", enabled)
        assertTrue("auloud.testNativeAudio=true requires successful JNI loading", NativeSentence.available)
    }
}
