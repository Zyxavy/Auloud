package app.auloud.player.tts

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.auloud.player.ui.Button
import app.auloud.player.ui.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import app.auloud.player.ui.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.auloud.player.BuildConfig
import app.auloud.player.R
import app.auloud.player.tts.VoiceAuditionViewModel.UiState
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.AuloudListRow
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.ui.SectionHeader

@Composable
fun VoiceAuditionScreen(
    state: UiState,
    onBack: () -> Unit,
    onSelectTier: (VoiceTier) -> Unit,
    onCheckSpeed: () -> Unit,
    checkingSpeed: Boolean,
    onSelectEngine: (String) -> Unit,
    onSelectVoice: (TtsRole, String) -> Unit,
    onSetVoiceFavorite: (String, Boolean) -> Unit,
    onSetSpeed: (TtsRole, Float) -> Unit,
    onPreview: (TtsRole) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    beepCheckAvailable: Boolean = false,
    beepStatus: String? = null,
    onRunBeepCheck: (() -> Unit)? = null,
    onCalibrateLevels: () -> Unit = {},
    packControls: @Composable () -> Unit = {}
) {
    Column(modifier = modifier.fillMaxSize()) {
        AuloudTopAppBar(title = "Voices", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            SectionHeader("Live voices")
            Column(Modifier.selectableGroup()) {
                VoiceTier.entries.forEach { tier ->
                    val options = state.options
                    val selected = tier == state.tier
                    val enabled = options.available(tier) && !checkingSpeed
                    val label = when (tier) {
                        VoiceTier.Automatic -> "Automatic"
                        VoiceTier.Light -> "Light"
                        VoiceTier.Balanced -> "Balanced"
                        VoiceTier.High -> "High"
                    }
                    AuloudListRow(
                        label = label,
                        supporting = tierDescription(tier, state),
                        modifier = Modifier.selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.RadioButton,
                            onClick = { onSelectTier(tier) }
                        ),
                        trailing = { RadioButton(selected = selected, enabled = enabled, onClick = null) }
                    )
                }
            }
            state.tierNotice?.let { Text(it, modifier = Modifier.padding(horizontal = 16.dp)) }
            if (state.options.liveIds.any { !it.startsWith("system:") }) {
                OutlinedButton(
                    onClick = onCheckSpeed,
                    enabled = !checkingSpeed && state.previewingRole == null && !state.calibrating,
                    modifier = Modifier.padding(horizontal = 16.dp)
                ) { Text(if (checkingSpeed) "Checking speed..." else "Check device speed") }
                Text(
                    "Tests installed packs silently at normal speed. Automatic picks the fastest pack " +
                        "that reaches 1.5x. Otherwise it uses Android.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            packControls()
            val other = if (state.checkingPacks) emptyList() else visibleEngines(state.renderEngines, BuildConfig.DEBUG)
            if (other.isNotEmpty()) {
                SectionHeader("More voices for rendering")
                other.forEach { namespace ->
                    val selected = state.tier == null && namespace == state.selectedEngine
                    AuloudListRow(
                        label = engineDisplayName(namespace),
                        modifier = Modifier.selectable(
                            selected = selected,
                            enabled = !checkingSpeed,
                            role = Role.RadioButton,
                            onClick = { onSelectEngine(namespace) }
                        ),
                        trailing = { RadioButton(selected = selected, onClick = null) }
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            RoleCard(
                role = TtsRole.Narrator,
                title = "Narrator",
                supporting = "Reads the story",
                engineName = state.selectedEngine,
                voiceId = state.narratorVoiceId,
                speed = state.narratorSpeed,
                voices = state.engineVoices,
                favoriteVoiceIds = state.favoriteVoiceIds,
                onSetVoiceFavorite = onSetVoiceFavorite,
                previewing = state.previewingRole == TtsRole.Narrator,
                onSelectVoice = onSelectVoice,
                onSetSpeed = onSetSpeed,
                onPreview = onPreview,
                checkingSpeed = checkingSpeed,
                onStop = onStop,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Spacer(Modifier.height(16.dp))
            RoleCard(
                role = TtsRole.Dialogue,
                title = "Dialogue",
                supporting = "Reads what characters say",
                engineName = state.selectedEngine,
                voiceId = state.dialogueVoiceId,
                speed = state.dialogueSpeed,
                voices = state.engineVoices,
                favoriteVoiceIds = state.favoriteVoiceIds,
                onSetVoiceFavorite = onSetVoiceFavorite,
                previewing = state.previewingRole == TtsRole.Dialogue,
                onSelectVoice = onSelectVoice,
                onSetSpeed = onSetSpeed,
                onPreview = onPreview,
                checkingSpeed = checkingSpeed,
                onStop = onStop,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            state.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            // ST6: level match for live streaming (system pair only; the
            // stream plays full volume until the pair matches).
            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = onCalibrateLevels,
                enabled = !checkingSpeed && state.canCalibrateLevels && !state.calibrating,
                modifier = Modifier.padding(horizontal = 16.dp)
            ) {
                Text(if (state.calibrating) "Matching..." else "Match voice levels")
            }
            Text(
                text = "Makes narrator and dialogue equally loud",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
            state.levelNote?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            // RN10: debug-only beep self-check (release builds never see
            // this card: the host passes false there).
            if (beepCheckAvailable && onRunBeepCheck != null) {
                Spacer(Modifier.height(16.dp))
                SectionHeader("Developer")
                BeepSelfCheckCard(
                    status = beepStatus,
                    onRun = onRunBeepCheck,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * RN10: debug-only beep self-check card (voice lab bottom section).
 *
 * Minimal trigger only: one button rendering the 4-tone test chapter
 * through the real render chain, one status line with the result. Full
 * render UI is RN9. The host hides this card in release builds.
 */
@Composable
private fun BeepSelfCheckCard(
    status: String?,
    onRun: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(text = "Beep self-check (debug)", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Renders a 4-tone test chapter through the real render " +
                "chain and validates it. Used to measure encoder delay.",
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(8.dp))
        Button(onClick = onRun) { Text("Render beep chapter") }
        status?.let {
            Spacer(Modifier.height(4.dp))
            Text(text = it, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RoleCard(
    role: TtsRole,
    title: String,
    supporting: String,
    engineName: String,
    voiceId: String,
    speed: Float,
    voices: List<TtsVoice>,
    favoriteVoiceIds: Set<String>,
    onSetVoiceFavorite: (String, Boolean) -> Unit,
    previewing: Boolean,
    checkingSpeed: Boolean,
    onSelectVoice: (TtsRole, String) -> Unit,
    onSetSpeed: (TtsRole, Float) -> Unit,
    onPreview: (TtsRole) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedCard(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            VoicePicker(
                label = "$title voice",
                supporting = if (voiceId.isEmpty()) "No voice chosen"
                else voiceDisplayLabel(voiceId, voices.firstOrNull { it.id == voiceId }?.localeTag, voices),
                voices = voices,
                favoriteVoiceIds = favoriteVoiceIds,
                onSetVoiceFavorite = onSetVoiceFavorite,
            ) { id -> onSelectVoice(role, id) }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Speed", style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { onSetSpeed(role, speed - 0.25f) },
                        enabled = speed > MIN_TTS_SPEED + 0.001f
                    ) { AuloudIcon(R.drawable.ic_remove, "Slower $title voice") }
                    Text(
                        text = "%.2fx".format(speed),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    IconButton(
                        onClick = { onSetSpeed(role, speed + 0.25f) },
                        enabled = speed < MAX_TTS_SPEED - 0.001f
                    ) { AuloudIcon(R.drawable.ic_add, "Faster $title voice") }
                }
            }
            Spacer(Modifier.height(8.dp))
            VoicePreviewActions(voiceId, voices, favoriteVoiceIds, onSetVoiceFavorite) {
                if (previewing) {
                    FilledTonalButton(
                        onClick = onStop,
                        modifier = Modifier.semantics { contentDescription = "Stop $title sample" }
                    ) {
                        AuloudIcon(R.drawable.ic_stop, null)
                        Spacer(Modifier.padding(horizontal = 4.dp))
                        Text("Stop")
                    }
                } else {
                    FilledTonalButton(
                        onClick = { onPreview(role) },
                        enabled = !checkingSpeed && voices.any { it.id == voiceId },
                        modifier = Modifier.semantics { contentDescription = "Play $title sample" }
                    ) {
                        AuloudIcon(R.drawable.ic_play_arrow, null)
                        Spacer(Modifier.padding(horizontal = 4.dp))
                        Text("Play sample")
                    }
                }
            }
            if (engineName.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = engineDisplayName(engineName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun tierDescription(tier: VoiceTier, state: UiState): String {
    val options = state.options
    if (tier == VoiceTier.Automatic) {
        return if (options.available(tier)) "Recommended on this device (${options.recommended.name})"
        else "Waiting for an offline voice"
    }
    if (tier == VoiceTier.Light) {
        return if (options.available(tier)) "Offline Android voices" else "Install an offline Android voice"
    }
    val pack = if (tier == VoiceTier.Balanced) "Piper (Lessac or Joe)" else "Kitten Nano FP32"
    val speed = options.speeds[tier]
    return when {
        state.checkingPacks -> "Checking $pack..."
        BuildConfig.FLAVOR == "core" -> "$pack requires the full app"
        !supportsLocalNeural(android.os.Build.SUPPORTED_ABIS.toList()) -> "Unsupported processor"
        options.liveIds.none { it.startsWith("${tier.engine}:") } -> "$pack needs a verified local pack"
        speed == null -> "$pack, speed untested"
        speed == 0f -> "$pack, speed check failed"
        else -> "$pack, %.2fx".format(speed) + if (options.available(tier)) "" else " (render only)"
    }
}
