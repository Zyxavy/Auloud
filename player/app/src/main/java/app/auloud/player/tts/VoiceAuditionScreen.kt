package app.auloud.player.tts

import androidx.compose.foundation.selection.selectable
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import app.auloud.player.ui.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import app.auloud.player.ui.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

/**
 * PW8: voice settings + audition screen (settings entry pushes here).
 *
 * Engine rows (recommended marked), one card per role (voice dropdown
 * of the selected engine, speed stepper, play sample/stop), error line.
 * Pure content: state in, callbacks out — previewable, nothing to mock.
 * Keep scrolling simple (one scroll column; the Tab E is slow).
 *
 * DEVICE-TEST (user on the Tab E): pick voices for both roles, preview
 * each, switch engine (voices remap), confirm choices survive a restart.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceAuditionScreen(
    state: UiState,
    onBack: () -> Unit,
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
    onCalibrateLevels: () -> Unit = {}
) {
    Column(modifier = modifier.fillMaxSize()) {
        AuloudTopAppBar(title = "Voices", onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            SectionHeader("Speech engine")
            if (state.engines.isEmpty()) {
                Text(
                    text = "No voices are ready yet. Android voices appear a few seconds after the app starts.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            } else {
                visibleEngines(state.engines, BuildConfig.DEBUG).forEach { namespace ->
                    val recommended = namespace == state.recommendation?.namespace
                    AuloudListRow(
                        label = if (recommended) "${engineDisplayName(namespace)} (recommended)" else engineDisplayName(namespace),
                        modifier = Modifier.selectable(
                            selected = namespace == state.selectedEngine,
                            role = Role.RadioButton,
                            onClick = { onSelectEngine(namespace) }
                        ),
                        trailing = {
                            RadioButton(
                                selected = namespace == state.selectedEngine,
                                onClick = null
                            )
                        }
                    )
                }
                state.recommendation?.let {
                    Text(
                        text = it.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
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
                enabled = state.canCalibrateLevels && !state.calibrating,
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

@OptIn(ExperimentalMaterial3Api::class)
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
    onSelectVoice: (TtsRole, String) -> Unit,
    onSetSpeed: (TtsRole, Float) -> Unit,
    onPreview: (TtsRole) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember(role, voices) { mutableStateOf(false) }
    OutlinedCard(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = it && voices.isNotEmpty() }
            ) {
                OutlinedTextField(
                    value = if (voiceId.isEmpty()) "No voice chosen" else voiceDisplayLabel(voiceId, voices.firstOrNull { it.id == voiceId }?.localeTag, voices),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Voice") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    modifier = Modifier.menuAnchor().fillMaxWidth()
                )
                ExposedDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    VoiceMenuItems(
                        voices = voices,
                        favoriteVoiceIds = favoriteVoiceIds,
                        onSetVoiceFavorite = onSetVoiceFavorite,
                    ) { id ->
                        onSelectVoice(role, id)
                        expanded = false
                    }
                }
            }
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
                    ) { AuloudIcon(R.drawable.ic_remove, "Slower") }
                    Text(
                        text = "%.2fx".format(speed),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    IconButton(
                        onClick = { onSetSpeed(role, speed + 0.25f) },
                        enabled = speed < MAX_TTS_SPEED - 0.001f
                    ) { AuloudIcon(R.drawable.ic_add, "Faster") }
                }
            }
            Spacer(Modifier.height(8.dp))
            VoicePreviewActions(voiceId, voices, favoriteVoiceIds, onSetVoiceFavorite) {
                if (previewing) {
                    FilledTonalButton(onClick = onStop) {
                        AuloudIcon(R.drawable.ic_stop, null)
                        Spacer(Modifier.padding(horizontal = 4.dp))
                        Text("Stop")
                    }
                } else {
                    FilledTonalButton(onClick = { onPreview(role) }, enabled = voiceId.isNotEmpty()) {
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
