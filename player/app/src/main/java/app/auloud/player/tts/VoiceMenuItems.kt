package app.auloud.player.tts

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import app.auloud.player.R
import app.auloud.player.ui.AuloudIcon

internal fun voiceMenuOrder(
    voices: List<TtsVoice>,
    favoriteVoiceIds: Set<String>,
    excludedVoiceId: String? = null
): List<TtsVoice> = voices.filter { it.id != excludedVoiceId }
    .sortedByDescending { it.id in favoriteVoiceIds }

@Composable
internal fun VoiceMenuItems(
    voices: List<TtsVoice>,
    favoriteVoiceIds: Set<String>,
    onSetVoiceFavorite: (String, Boolean) -> Unit,
    excludedVoiceId: String? = null,
    onSelect: (String) -> Unit
) {
    val ordered = remember(voices, favoriteVoiceIds, excludedVoiceId) {
        voiceMenuOrder(voices, favoriteVoiceIds, excludedVoiceId)
    }
    ordered.forEach { voice ->
        key(voice.id) {
            val label = voiceDisplayLabel(voice.id, voice.localeTag, voices)
            val favorite = voice.id in favoriteVoiceIds
            DropdownMenuItem(
                text = { Text(label) },
                onClick = { onSelect(voice.id) },
                trailingIcon = {
                    VoiceFavoriteButton(label, favorite) { onSetVoiceFavorite(voice.id, it) }
                }
            )
        }
    }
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
