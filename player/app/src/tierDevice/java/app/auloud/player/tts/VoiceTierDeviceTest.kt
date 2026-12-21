package app.auloud.player.tts

import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.BuildConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Device coverage for tier selection and audition using real on-device engines. */
class VoiceTierDeviceTest {
    private class SilentAudioPlayer : AudioPlayer {
        val played = CopyOnWriteArrayList<SynthesizedAudio>()
        var releases = 0

        override fun play(audio: SynthesizedAudio) {
            played += audio
        }

        override fun stop() = Unit

        override fun release() {
            releases++
        }
    }

    @Test(timeout = 180_000)
    fun voiceTiersUseVerifiedLocalVoicesAndFallBackWhenPacksDisappear() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("app.auloud.player.tierbench", context.packageName)
        val prefs = context.getSharedPreferences(PrefsTtsStore.PREFS_NAME, 0)
        prefs.edit().clear().commit()
        val store = PrefsTtsStore(prefs)
        val root = File(context.filesDir, "voices")
        val packs = ModelPacks.scan(listOf(root))
        val driver = AndroidSystemTtsDriver(context)
        val graph = buildEngineRegistry(
            scratchDir = File(context.cacheDir, "tier-device-tts"),
            driverFactory = { driver },
            packsOf = { packs },
            debug = false
        )
        val audio = SilentAudioPlayer()
        val vm = VoiceAuditionViewModel(graph.registry, store, audio, defaultSystemVoice = {
            driver.defaultVoiceName()?.let { "system:$it" }
        })
        suspend fun preview(role: TtsRole): Long {
            val before = audio.played.size
            val start = System.nanoTime()
            vm.preview(role)
            withTimeout(60_000) {
                while (audio.played.size == before) {
                    check(vm.state.value.error == null) { vm.state.value.error.orEmpty() }
                    delay(20)
                }
            }
            val result = audio.played.last()
            check(result.sampleRateHz > 0 && result.samples.any { it != 0f })
            return (System.nanoTime() - start) / 1_000_000
        }
        fun report(message: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                putString("stream", "P5 $message\n")
            })
        }

        try {
            withTimeout(15_000) { while (!driver.isReady) delay(20) }
            vm.refresh()
            val eligibleIds = eligibleLiveVoiceIds(packs)
            vm.updateLiveVoices(eligibleIds)

            assertTrue("System TTS must be available", vm.state.value.options.available(VoiceTier.Light))
            assertFalse(vm.state.value.options.liveIds.any { it.startsWith("kokoro:") })
            assertTrue(vm.state.value.options.liveIds.all { id ->
                !id.startsWith("piper:") && !id.startsWith("kitten:") || id in eligibleIds
            })

            vm.selectTier(VoiceTier.Light)
            assertEquals(VoiceTier.Light, vm.state.value.tier)
            assertEquals(VoiceTier.Light, store.voiceTier())
            assertTrue(store.voiceId(TtsRole.Narrator).startsWith("system:"))
            assertTrue(store.voiceId(TtsRole.Dialogue).startsWith("system:"))

            report("Android cold preview ms=${preview(TtsRole.Narrator)}")
            preview(TtsRole.Dialogue)

            val piperAvailable = graph.registry.allVoices().any { it.engine == "piper" && it.id in eligibleIds }
            val kittenAvailable = graph.registry.allVoices().any { it.engine == "kitten" && it.id in eligibleIds }
            if (BuildConfig.FLAVOR == "full") {
                assertTrue("Full flavor needs the Piper device pack", piperAvailable)
                assertTrue("Full flavor needs the nano-fp32 Kitten device pack", kittenAvailable)
            }
            if (piperAvailable && kittenAvailable) {
                assertTrue("A verified Piper tier should be selectable", vm.state.value.options.available(VoiceTier.Balanced))
                assertTrue("A verified Kitten tier should be selectable", vm.state.value.options.available(VoiceTier.High))

                vm.selectTier(VoiceTier.Balanced)
                assertEquals(VoiceTier.Balanced, store.voiceTier())
                assertTrue(store.voiceId(TtsRole.Narrator).startsWith("piper:"))
                report("Piper cold preview ms=${preview(TtsRole.Dialogue)}")
                val piperDialogue = store.voiceId(TtsRole.Dialogue)
                assertTrue(piperDialogue.startsWith("piper:"))

                vm.selectTier(VoiceTier.High)
                assertEquals(VoiceTier.High, store.voiceTier())
                assertTrue(store.voiceId(TtsRole.Narrator).startsWith("kitten:"))
                assertTrue(store.voiceId(TtsRole.Dialogue).startsWith("kitten:"))
                assertTrue("Dialogue should remap when the tier changes", store.voiceId(TtsRole.Dialogue) != piperDialogue)

                val verifiedNeuralIds = eligibleIds.filter { it.startsWith("piper:") || it.startsWith("kitten:") }.toSet()
                assertTrue(verifiedNeuralIds.isNotEmpty())
                assertTrue(vm.state.value.options.liveIds.containsAll(verifiedNeuralIds))

                vm.selectVoice(TtsRole.Dialogue, "kitten:1")
                assertEquals("kitten:1", PrefsTtsStore(prefs).voiceId(TtsRole.Dialogue))
                report("Kitten cold preview ms=${preview(TtsRole.Narrator)}")
                preview(TtsRole.Dialogue)
                val removed = File(context.filesDir, "removed-voices")
                check(root.renameTo(removed))
                try {
                    vm.updateLiveVoices(eligibleLiveVoiceIds(ModelPacks.scan(listOf(root))))
                } finally {
                    check(removed.renameTo(root))
                }
                assertEquals(VoiceTier.Light, store.voiceTier())
                assertTrue(store.voiceId(TtsRole.Narrator).startsWith("system:"))
                assertTrue(store.voiceId(TtsRole.Dialogue).startsWith("system:"))
                vm.selectTier(VoiceTier.Balanced)
                vm.selectTier(VoiceTier.High)
                assertEquals("Unavailable neural tiers stay on System", VoiceTier.Light, store.voiceTier())

                vm.updateLiveVoices(eligibleLiveVoiceIds(packs))
                val measured = measureLiveSpeeds(packs, eligibleIds)
                report("Normal speed ratios $measured")
                assertEquals(setOf(VoiceTier.Balanced, VoiceTier.High), measured.keys)
                assertTrue(measured.values.all { it.isFinite() && it > 0f })
                vm.applySpeedCheck(measured)
                assertEquals(measured, PrefsTtsStore(prefs).measuredSpeeds())
                vm.selectTier(VoiceTier.Automatic)
                assertEquals(VoiceTier.Automatic, store.voiceTier())
                report("Automatic selected ${vm.state.value.selectedEngine}")
            } else {
                assertFalse("Unavailable Piper tier must not be selected", vm.state.value.options.available(VoiceTier.Balanced))
                assertFalse("Unavailable Kitten tier must not be selected", vm.state.value.options.available(VoiceTier.High))
                vm.selectTier(VoiceTier.Balanced)
                vm.selectTier(VoiceTier.High)
                assertEquals(VoiceTier.Light, store.voiceTier())
                assertTrue("Core exposes no neural ids", vm.state.value.options.liveIds.none {
                    it.startsWith("piper:") || it.startsWith("kitten:")
                })
            }
        } finally {
            vm.clear()
            graph.release()
            assertTrue(graph.registry.allVoices().isEmpty())
        }
        assertEquals(1, audio.releases)
        assertFalse("Graph release shuts down the Android TTS driver", driver.isReady)
    }
}
