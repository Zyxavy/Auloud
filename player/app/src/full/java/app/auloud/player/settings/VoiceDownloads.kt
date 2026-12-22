package app.auloud.player.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.auloud.player.receive.VoiceDownload
import app.auloud.player.receive.VoicePackOutcome
import app.auloud.player.receive.installVoiceDownload
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.tts.ModelPacks
import app.auloud.player.tts.supportsLocalNeural
import app.auloud.player.ui.Button
import app.auloud.player.ui.OutlinedButton
import app.auloud.player.ui.SectionHeader
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun VoiceDownloads(liveIds: Set<String>, enabled: Boolean, onInstalled: suspend () -> Unit) {
    if (!supportsLocalNeural(android.os.Build.SUPPORTED_ABIS.toList())) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        message = "Checking and installing the voice pack…"
        scope.launch {
            try {
                val outcome = withContext(Dispatchers.IO) {
                    val models = File(BooksRootResolver.defaultBooksRoot(context), ModelPacks.MODELS_DIR_NAME)
                    val stream = context.contentResolver.openInputStream(uri) ?: throw IOException()
                    stream.use { installVoiceDownload(it, context.cacheDir, models) }
                }
                message = when (outcome) {
                    is VoicePackOutcome.Installed -> "Installed ${outcome.displayName}. Choose it above to hear a sample."
                    is VoicePackOutcome.Duplicate -> "${outcome.displayName} is already installed."
                    is VoicePackOutcome.Failed -> outcome.problems.joinToString(" ")
                }
                if (outcome !is VoicePackOutcome.Failed) onInstalled()
            } catch (_: IOException) {
                message = "Could not install. Check the download and available storage, then try again."
            } catch (_: SecurityException) {
                message = "Cannot read this file. Choose it again from Downloads."
            } finally {
                busy = false
            }
        }
    }
    val missing = VoiceDownload.entries.filter { voice -> liveIds.none { it.startsWith("${voice.tier.engine}:") } }
    if (missing.isNotEmpty()) {
        SectionHeader("Download voices")
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text("Download a pack in your browser. Then choose the .tar.bz2 file from Downloads. Voices work offline.",
                style = MaterialTheme.typography.bodyMedium)
            for (voice in missing) {
                OutlinedButton(enabled = enabled && !busy, onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(voice.url)))
                    } catch (_: ActivityNotFoundException) {
                        message = "Open the download link on another device and copy the file to this tablet."
                    }
                }) {
                    Text("Download ${voice.tier.name} · ${voice.pack.displayName} (${(voice.bytes + 500_000) / 1_000_000} MB)")
                }
            }
            Button(enabled = enabled && !busy, onClick = { picker.launch(arrayOf("*/*")) }) {
                Text("Install downloaded pack")
            }
        }
    }
    message?.let {
        Text(it, Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
}
