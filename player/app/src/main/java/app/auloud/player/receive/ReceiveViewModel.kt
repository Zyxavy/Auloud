package app.auloud.player.receive

import app.auloud.player.data.LibraryRepository
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.ModelPacks
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Slice 20 TR1: UI state for the Receive screen (plain class, cleared in
 * `MainActivity.onDestroy` like the import driver).
 */
data class ReceiveUiState(
    val listening: Boolean = false,
    val ip: String? = null,
    val port: Int = ReceiveServer.RECEIVE_PORT,
    val code: String = "",
    val busy: Boolean = false,
    val lastResult: String? = null,
    val error: String? = null,
    /** True after an explicit Stop: the screen offers "Start again" instead of "Starting...". */
    val stopped: Boolean = false,
    /** True when this build and device accept local voice packs on `POST /voice-pack`. */
    val voicePacksEnabled: Boolean = false
) {
    fun afterStop() = copy(listening = false, busy = false, stopped = true)

    fun afterListening(ip: String?, code: String) =
        copy(listening = true, ip = ip, code = code, error = null, stopped = false)
}

class ReceiveViewModel(
    private val booksRoot: String,
    private val cacheDir: String = booksRoot,
    private val storage: BundleStorage,
    private val library: LibraryRepository,
    private val onSettled: (ReceiveOutcome) -> Unit = {},
    private val voicePacksEnabled: Boolean = false,
    private val modelsRoot: String = File(booksRoot, ModelPacks.MODELS_DIR_NAME).path,
) {
    private val _state = MutableStateFlow(ReceiveUiState(voicePacksEnabled = voicePacksEnabled))
    val state: StateFlow<ReceiveUiState> = _state
    private var server: ReceiveServer? = null

    private val discovery = DiscoveryResponder(android.os.Build.MODEL)
    private var foreground = false

    fun resume() {
        foreground = true
        if (!state.value.stopped) start()
    }

    fun pause() {
        foreground = false
        closeListeners()
    }

    /** Binds the receiver and shows a fresh pairing code (no-op when live). */
    fun start() {
        if (!foreground || server?.isAlive == true) return
        val code = ReceiveServer.newPairingCode()
        val candidate = ReceiveServer(
            port = ReceiveServer.RECEIVE_PORT,
            pairingCode = code,
            booksRoot = booksRoot,
            cacheDir = cacheDir,
            storage = storage,
            library = library,
            onReceiveStarted = { _state.update { it.copy(busy = true) } },
            onReceiveFinished = { outcome ->
                _state.update { it.copy(busy = false, lastResult = describe(outcome)) }
                if (outcome is ReceiveOutcome.Imported || outcome is ReceiveOutcome.Duplicate) {
                    onSettled(outcome)
                }
            },
            voicePacksEnabled = voicePacksEnabled,
            modelsRoot = modelsRoot,
            onVoicePackFinished = { outcome ->
                _state.update { it.copy(busy = false, lastResult = describeVoicePack(outcome)) }
            }
        )
        try {
            candidate.start()
        } catch (e: IOException) {
            _state.update {
                it.copy(
                    listening = false,
                    stopped = false,
                    error = "port ${ReceiveServer.RECEIVE_PORT}: " +
                        "port busy (${e.message ?: "another receiver?"})"
                )
            }
            return
        }
        server = candidate
        try {
            discovery.start()
        } catch (_: IOException) {
            // Manual pairing still works when the UDP port is busy.
        }
        _state.update { it.afterListening(ReceiveAddresses.deviceIpv4(), code) }
    }

    fun stop() {
        closeListeners()
        _state.update { it.afterStop() }
    }

    private fun closeListeners() {
        discovery.stop()
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        server = null
        _state.update { it.copy(listening = false, busy = false, code = "") }
    }

    fun clear() {
        pause()
    }

    private fun describe(outcome: ReceiveOutcome): String = when (outcome) {
        is ReceiveOutcome.Imported -> if (outcome.updated) "Updated ${outcome.title}" else "Received ${outcome.title}"
        is ReceiveOutcome.Duplicate -> "Already on tablet: ${outcome.title}"
        is ReceiveOutcome.Failed -> outcome.problems.joinToString("; ")
    }

    private fun describeVoicePack(outcome: VoicePackOutcome): String = when (outcome) {
        is VoicePackOutcome.Installed -> "Installed ${outcome.displayName}. Open Choose voices to try it."
        is VoicePackOutcome.Duplicate -> "${outcome.displayName} is already installed."
        is VoicePackOutcome.Failed -> outcome.problems.joinToString("; ")
    }
}
