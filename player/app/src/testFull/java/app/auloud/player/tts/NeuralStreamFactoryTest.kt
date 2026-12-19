package app.auloud.player.tts

import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NeuralStreamFactoryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectsMissingMixedAndUnmeasuredModelsBeforeNativeLoad() {
        val voice = "piper:en_US-lessac-medium"
        assertNull(neuralStreamDriver(emptyList(), voice, voice))
        val dir = folder.newFolder()
        File(dir, "tokens.txt").writeText("token")
        File(dir, "espeak-ng-data").mkdir()
        File(dir, "en_US-lessac-medium.onnx").writeText("different model")
        val packs = ModelPacks.scan(listOf(dir))
        assertNull(neuralStreamDriver(packs, voice, voice))
        assertNull(neuralStreamDriver(packs, voice, "kitten:1"))
        File(dir, "model.fp32.onnx").writeText("different model")
        File(dir, "voices.bin").writeText("speakers")
        assertNull(neuralStreamDriver(ModelPacks.scan(listOf(dir)), "kitten:0", "kitten:1"))
    }
}
