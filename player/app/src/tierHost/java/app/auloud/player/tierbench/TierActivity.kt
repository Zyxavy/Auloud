package app.auloud.player.tierbench

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.auloud.player.BuildConfig
import app.auloud.player.tts.VoiceAuditionScreen
import app.auloud.player.tts.VoiceAuditionViewModel
import app.auloud.player.tts.VoiceTier
import app.auloud.player.tts.VoiceOptions
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.ThemeMode

/** Test-only activity that hosts the real voice screen without app startup. */
class TierActivity : ComponentActivity() {
    private var tier by mutableStateOf(VoiceTier.Light)
    private val options by lazy {
        val full = BuildConfig.FLAVOR == "full"
        VoiceOptions(
            liveIds = if (full) setOf("system:test", "piper:test", "kitten:test") else setOf("system:test"),
            speeds = if (full) mapOf(VoiceTier.Balanced to 2f, VoiceTier.High to 2f) else emptyMap(),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AuloudTheme(ThemeMode.Light) {
                VoiceAuditionScreen(
                    state = VoiceAuditionViewModel.UiState(
                        tier = tier,
                        options = options,
                        checkingPacks = false,
                    ),
                    onBack = {},
                    onSelectTier = { tier = it },
                    onCheckSpeed = {},
                    checkingSpeed = false,
                    onSelectEngine = {},
                    onSelectVoice = { _, _ -> },
                    onSetVoiceFavorite = { _, _ -> },
                    onSetSpeed = { _, _ -> },
                    onPreview = {},
                    onStop = {},
                )
            }
        }
    }
}
