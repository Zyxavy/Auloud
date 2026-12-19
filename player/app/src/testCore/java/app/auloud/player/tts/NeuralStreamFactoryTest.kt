package app.auloud.player.tts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NeuralStreamFactoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun core_supportsLocalNeuralIsAlwaysFalse() {
        assertFalse(supportsLocalNeural(listOf("arm64-v8a")))
        assertFalse(supportsLocalNeural(listOf("armeabi-v7a")))
        assertFalse(supportsLocalNeural(listOf("arm64-v8a", "armeabi-v7a")))
        assertFalse(supportsLocalNeural(listOf("x86_64", "x86")))
        assertFalse(supportsLocalNeural(emptyList()))
    }

    @Test
    fun core_eligibleLiveVoiceIdsAndDriverStayDisabled() {
        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(emptyList()))
        assertNull(neuralStreamDriver(emptyList(), PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID))
        assertNull(neuralStreamDriver(emptyList(), "kitten:0", "kitten:1", muted = true))

        val dir = folder.newFolder("piper")
        File(dir, "$PIPER_LESSAC_STEM.onnx").writeText("model")
        File(dir, PIPER_TOKENS_FILENAME).writeText("tokens")
        File(dir, PIPER_ESPEAK_DIRNAME).apply { mkdirs() }.resolve("phontab").writeBytes(byteArrayOf(1))
        val packs = ModelPacks.scan(listOf(dir))

        assertEquals(emptySet<String>(), eligibleLiveVoiceIds(packs))
        assertNull(neuralStreamDriver(packs, PIPER_LESSAC_VOICE_ID, PIPER_LESSAC_VOICE_ID))
        assertNull(neuralStreamDriver(packs, "kitten:0", "kitten:1"))
    }
}
