package app.auloud.player.tts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.auloud.player.R
import app.auloud.player.ui.AuloudIcon
import app.auloud.player.ui.AuloudListRow
import app.auloud.player.ui.TextButton

internal fun voiceMenuOrder(
    voices: List<TtsVoice>,
    favoriteVoiceIds: Set<String>,
    excludedVoiceId: String? = null
): List<TtsVoice> = voices.filter { it.id != excludedVoiceId }
    .sortedByDescending { it.id in favoriteVoiceIds }

internal fun filterVoices(voices: List<TtsVoice>, query: String): List<TtsVoice> {
    if (query.isBlank()) return voices
    val terms = query.trim().split(Regex("\\s+"))
    return voices.filter { voice ->
        val label = voiceLabel(voice.id, voice.localeTag)
        terms.all { term -> label.contains(term, ignoreCase = true) || voice.id.contains(term, ignoreCase = true) }
    }
}

@Composable
internal fun VoicePicker(
    label: String,
    supporting: String,
    voices: List<TtsVoice>,
    favoriteVoiceIds: Set<String>,
    onSetVoiceFavorite: (String, Boolean) -> Unit,
    enabled: Boolean = voices.isNotEmpty(),
    excludedVoiceId: String? = null,
    clearLabel: String? = null,
    onSelect: (String) -> Unit
) {
    var open by remember(label) { mutableStateOf(false) }
    AuloudListRow(
        label = label,
        supporting = supporting,
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { open = true },
        trailing = if (enabled) ({ AuloudIcon(R.drawable.ic_expand_more, null) }) else null,
    )
    if (!open || !enabled) return

    var query by remember { mutableStateOf("") }
    val ordered = remember(voices, favoriteVoiceIds, excludedVoiceId) {
        voiceMenuOrder(voices, favoriteVoiceIds, excludedVoiceId)
    }
    val matches = remember(ordered, query) { filterVoices(ordered, query) }
    fun select(id: String) {
        open = false
        onSelect(id)
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(label) },
        text = {
            val searchFocus = remember { FocusRequester() }
            LaunchedEffect(searchFocus) { searchFocus.requestFocus() }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("Search voices") },
                    modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
                )
                if (matches.isEmpty()) {
                    Text(
                        if (ordered.isEmpty()) "No voices available" else "No matching voices",
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                } else {
                    key(query) {
                        LazyColumn(Modifier.heightIn(max = 340.dp)) {
                            items(matches, key = { it.id }) { voice ->
                                val name = voiceDisplayLabel(voice.id, voice.localeTag, voices)
                                AuloudListRow(
                                    name,
                                    modifier = Modifier.clickable(role = Role.Button) { select(voice.id) },
                                    supporting = voice.id.substringAfter(':'),
                                    trailing = {
                                        VoiceFavoriteButton(name, voice.id in favoriteVoiceIds) {
                                            onSetVoiceFavorite(voice.id, it)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = clearLabel?.let { action -> { TextButton(onClick = { select("") }) { Text(action) } } },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
    )
}

@Composable
internal fun VoicePreviewActions(
    voiceId: String?,
    voices: List<TtsVoice>,
    favoriteVoiceIds: Set<String>,
    onSetVoiceFavorite: (String, Boolean) -> Unit,
    preview: @Composable () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        preview()
        val voice = voices.firstOrNull { it.id == voiceId }
        if (voice != null) {
            val label = voiceDisplayLabel(voice.id, voice.localeTag, voices)
            VoiceFavoriteButton(label, voice.id in favoriteVoiceIds) {
                onSetVoiceFavorite(voice.id, it)
            }
        }
    }
}

@Composable
private fun VoiceFavoriteButton(label: String, favorite: Boolean, onChange: (Boolean) -> Unit) {
    IconToggleButton(checked = favorite, onCheckedChange = onChange) {
        AuloudIcon(
            if (favorite) R.drawable.ic_voice_star_filled else R.drawable.ic_voice_star,
            if (favorite) "Remove $label from favorites" else "Add $label to favorites"
        )
    }
}
