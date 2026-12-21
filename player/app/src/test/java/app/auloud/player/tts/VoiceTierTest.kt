package app.auloud.player.tts

import app.auloud.player.storage.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTierTest {
    private val prefs = FakeSharedPreferences()
    private val store = PrefsTtsStore(prefs)
    private val system = "system:offline"
    private val piper = "piper:en_US-lessac-medium"
    private val kitten = setOf("kitten:0", "kitten:1")
    private val verified = kitten + piper
    private val registry = EngineRegistry(
        listOf(
            FakeTtsEngine("system", listOf(system, "system:alpha")),
            FakeTtsEngine("piper", listOf(piper, "piper:other")),
            FakeTtsEngine("kitten", kitten.toList())
        )
    )

    private fun picker(ids: Set<String> = verified): VoiceAuditionViewModel =
        VoiceAuditionViewModel(registry, PrefsTtsStore(prefs), FakeAudioPlayer(), defaultSystemVoice = { system })
            .also { it.updateLiveVoices(ids) }

    @Test
    fun automaticUsesOnlyMeasuredInstalledPacksAndRemembersBothRoles() {
        val vm = picker()
        assertEquals(VoiceTier.Automatic, vm.state.value.tier)
        assertEquals(system, vm.state.value.narratorVoiceId)
        vm.applySpeedCheck(mapOf(VoiceTier.Balanced to 1.49f, VoiceTier.High to 1.5f))
        assertEquals("kitten:0", vm.state.value.narratorVoiceId)
        vm.selectVoice(TtsRole.Dialogue, "kitten:1")
        vm.clear()
        val reopened = picker()
        assertEquals(VoiceTier.Automatic, reopened.state.value.tier)
        assertEquals("kitten:1", reopened.state.value.dialogueVoiceId)
        reopened.updateLiveVoices(setOf(piper))
        assertEquals(system, reopened.state.value.dialogueVoiceId)
        assertEquals(system, reopened.state.value.narratorVoiceId)
        assertTrue("piper" in reopened.state.value.renderEngines)
        reopened.clear()
    }

    @Test
    fun manualChoiceSurvivesAFasterAlternativeAndRejectsUnverifiedSiblings() {
        val vm = picker()
        vm.selectTier(VoiceTier.Balanced)
        assertEquals(listOf(piper), vm.state.value.engineVoices.map { it.id })
        vm.selectVoice(TtsRole.Narrator, "piper:other")
        vm.applySpeedCheck(mapOf(VoiceTier.Balanced to 1.8f, VoiceTier.High to 2.2f))
        assertEquals(piper, vm.state.value.narratorVoiceId)
        assertEquals(VoiceTier.Balanced, store.voiceTier())
        vm.selectTier(VoiceTier.Automatic)
        assertEquals("kitten:0", vm.state.value.narratorVoiceId)
        vm.clear()
    }

    @Test
    fun missingPackFallsBackAndSlowModelsStayAvailableForRendering() {
        val vm = picker()
        vm.selectTier(VoiceTier.High)
        vm.updateLiveVoices(emptySet())
        assertEquals(VoiceTier.Light, vm.state.value.tier)
        assertEquals(system, store.voiceId(TtsRole.Narrator))
        vm.selectTier(VoiceTier.Balanced)
        assertEquals(VoiceTier.Light, store.voiceTier())
        assertFalse(vm.state.value.options.available(VoiceTier.High))
        vm.selectEngine("piper")
        vm.selectVoice(TtsRole.Dialogue, "piper:other")
        assertEquals("piper:other", store.voiceId(TtsRole.Dialogue))
        assertEquals(null, store.voiceTier())
        vm.clear()
    }

    @Test
    fun oldCustomVoicesStayUnchangedUntilTheUserPicksATier() {
        store.setVoiceId(TtsRole.Narrator, "piper:other")
        val vm = picker()
        assertEquals("piper:other", vm.state.value.narratorVoiceId)
        assertEquals(null, vm.state.value.tier)
        vm.selectTier(VoiceTier.Light)
        assertEquals(system, vm.state.value.dialogueVoiceId)
        vm.clear()
    }
}
