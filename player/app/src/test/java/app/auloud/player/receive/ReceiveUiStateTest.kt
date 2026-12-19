package app.auloud.player.receive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiveUiStateTest {
    private val live = ReceiveUiState(listening = true, ip = "192.168.1.5", code = "123456", busy = true)

    @Test
    fun stoppingFlagsStoppedSoTheScreenCanOfferStart() {
        val s = live.afterStop()
        assertTrue(s.stopped)
        assertFalse(s.listening)
        assertFalse(s.busy)
    }

    @Test
    fun listeningAgainClearsStopped() {
        val s = live.afterStop().afterListening(ip = "10.0.0.2", code = "654321")
        assertFalse(s.stopped)
        assertTrue(s.listening)
    }

    @Test
    fun voicePacksEnabledDefaultsFalseAndSurvivesRestart() {
        assertFalse(ReceiveUiState().voicePacksEnabled)
        val enabled = ReceiveUiState(voicePacksEnabled = true)
            .afterListening(ip = "10.0.0.2", code = "654321")
            .afterStop()
            .afterListening(ip = "10.0.0.2", code = "111111")
        assertTrue(enabled.voicePacksEnabled)
        assertTrue(enabled.listening)
        assertFalse(enabled.stopped)
    }
}
