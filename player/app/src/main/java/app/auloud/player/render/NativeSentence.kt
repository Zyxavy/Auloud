package app.auloud.player.render

internal object NativeSentence {
    val available = try {
        System.loadLibrary("auloud_audio")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    fun process(pcm: ByteArray, samples: Int, gain: Double, cap: Double, output: FloatArray?): Float {
        val peak = run(pcm, samples, gain, cap, output)
        require(peak >= 0f) { "Invalid PCM16, output length or gain" }
        return peak
    }

    private external fun run(
        pcm: ByteArray,
        samples: Int,
        gain: Double,
        cap: Double,
        output: FloatArray?
    ): Float
}
