package app.auloud.player.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which System TTS voices the reader warms before the stream needs them. */
class VoiceWarmLogicTest {

    @Test
    fun narratorAndDialogueSystemVoicesAreBothWarmedNarratorFirst() {
        assertEquals(
            listOf("en-in-x-ena-local", "en-us-x-tpf-local"),
            VoiceWarmLogic.voicesToWarm(
                "system:en-in-x-ena-local", "system:en-us-x-tpf-local", null, emptySet()
            )
        )
    }

    @Test
    fun sameVoiceForBothRolesIsWarmedOnce() {
        assertEquals(
            listOf("en-us-x-tpf-local"),
            VoiceWarmLogic.voicesToWarm(
                "system:en-us-x-tpf-local", "system:en-us-x-tpf-local", null, emptySet()
            )
        )
    }

    @Test
    fun piperAndKittenVoicesAreSkipped() {
        assertEquals(
            listOf("en-us-x-tpf-local"),
            VoiceWarmLogic.voicesToWarm("piper:amy", "system:en-us-x-tpf-local", null, emptySet())
        )
        assertEquals(
            emptyList<String>(),
            VoiceWarmLogic.voicesToWarm("kitten:bella", "piper:amy", null, emptySet())
        )
    }

    @Test
    fun voicesAlreadyWarmedThisSessionAreSkipped() {
        assertEquals(
            listOf("en-us-x-tpf-local"),
            VoiceWarmLogic.voicesToWarm(
                "system:en-in-x-ena-local",
                "system:en-us-x-tpf-local",
                null,
                setOf("en-in-x-ena-local")
            )
        )
    }

    @Test
    fun startedStreamSkipsTheNarratorButStillWarmsDialogue() {
        assertEquals(
            listOf("en-us-x-tpf-local"),
            VoiceWarmLogic.voicesToWarm(
                "system:en-in-x-ena-local", "system:en-us-x-tpf-local", null, emptySet(),
                skipNarrator = true
            )
        )
    }

    @Test
    fun startedStreamWithOneSharedVoiceWarmsNothing() {
        assertEquals(
            emptyList<String>(),
            VoiceWarmLogic.voicesToWarm(
                "system:en-us-x-tpf-local", "system:en-us-x-tpf-local", null, emptySet(),
                skipNarrator = true
            )
        )
    }

    @Test
    fun voiceIsMarkedWarmedOnlyAfterSynthesisSucceeds() = runBlocking {
        val warmed = mutableSetOf<String>()
        VoiceWarmLogic.warmEach(listOf("a", "b"), warmed) { it == "a" }
        assertEquals(setOf("a"), warmed)
    }

    @Test
    fun cancellationLeavesNoUnfinishedNameWarmed() = runBlocking {
        val warmed = mutableSetOf<String>()
        try {
            VoiceWarmLogic.warmEach(listOf("a", "b"), warmed) {
                if (it == "b") throw CancellationException("left the screen")
                true
            }
        } catch (_: CancellationException) {
        }
        assertEquals(setOf("a"), warmed)
    }

    @Test
    fun blankVoiceUsesTheEngineDefaultLikeTheStream() {
        assertEquals(
            listOf("en-us-x-sfg-local"),
            VoiceWarmLogic.voicesToWarm("", "", "en-us-x-sfg-local", emptySet())
        )
        assertEquals(
            emptyList<String>(),
            VoiceWarmLogic.voicesToWarm("", "", null, emptySet())
        )
    }
}
