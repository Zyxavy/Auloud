package app.auloud.player.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.auloud.player.settings.ReaderModeStore

/**
 * RD6b: the reader's text options. Each setter updates the Compose state (so the
 * text changes at once) and the [ReaderModeStore] (so it survives reopening).
 */
@Stable
class TextOptionsState(private val store: ReaderModeStore) {
    var fontSize by mutableStateOf(store.fontSize())
        private set
    var lineSpacing by mutableStateOf(store.lineSpacing())
        private set
    var sepia by mutableStateOf(store.readerSepia())
        private set
    var speakerNames by mutableStateOf(store.speakerNames())
        private set
    var dialogueMarking by mutableStateOf(store.dialogueMarking())
        private set
    var paged by mutableStateOf(store.pagedReading())
        private set

    fun updateFontSize(value: ReaderFontSize) { fontSize = value; store.setFontSize(value) }
    fun updateLineSpacing(value: ReaderLineSpacing) { lineSpacing = value; store.setLineSpacing(value) }
    fun updateSepia(value: Boolean) { sepia = value; store.setReaderSepia(value) }
    fun updateSpeakerNames(value: Boolean) { speakerNames = value; store.setSpeakerNames(value) }
    fun updateDialogueMarking(value: Boolean) { dialogueMarking = value; store.setDialogueMarking(value) }
    fun updatePaged(value: Boolean) {
        paged = value
        store.setPagedReading(value)
    }
}

@Composable
fun rememberTextOptions(store: ReaderModeStore, bookId: Any): TextOptionsState =
    remember(bookId, store) { TextOptionsState(store) }

private val fontSizeLabels = listOf(
    ReaderFontSize.Small to "Small",
    ReaderFontSize.Medium to "Medium",
    ReaderFontSize.Large to "Large",
    ReaderFontSize.ExtraLarge to "Extra large"
)
private val spacingLabels = listOf(
    ReaderLineSpacing.Compact to "Compact",
    ReaderLineSpacing.Normal to "Normal",
    ReaderLineSpacing.Relaxed to "Relaxed"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextOptionsSheet(
    options: TextOptionsState,
    timingControls: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("Text options", style = MaterialTheme.typography.titleLarge)
            Text("Reading layout", style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !options.paged,
                    onClick = { options.updatePaged(false) },
                    shape = SegmentedButtonDefaults.itemShape(0, 2)
                ) { Text("Scroll") }
                SegmentedButton(
                    selected = options.paged,
                    onClick = { options.updatePaged(true) },
                    shape = SegmentedButtonDefaults.itemShape(1, 2)
                ) { Text("Pages") }
            }
            timingControls?.invoke()
            Text("Text size", style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                fontSizeLabels.forEachIndexed { i, (value, label) ->
                    SegmentedButton(
                        selected = options.fontSize == value,
                        onClick = { options.updateFontSize(value) },
                        shape = SegmentedButtonDefaults.itemShape(i, fontSizeLabels.size)
                    ) { Text(label, maxLines = 1) }
                }
            }
            Text("Line spacing", style = MaterialTheme.typography.labelLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                spacingLabels.forEachIndexed { i, (value, label) ->
                    SegmentedButton(
                        selected = options.lineSpacing == value,
                        onClick = { options.updateLineSpacing(value) },
                        shape = SegmentedButtonDefaults.itemShape(i, spacingLabels.size)
                    ) { Text(label, maxLines = 1) }
                }
            }
            SwitchRow("Sepia page", null, options.sepia, options::updateSepia)
            SwitchRow(
                "Speaker names",
                "Show who is speaking next to dialogue",
                options.speakerNames,
                options::updateSpeakerNames
            )
            SwitchRow("Dialogue color", null, options.dialogueMarking, options::updateDialogueMarking)
        }
    }
}

@Composable
private fun SwitchRow(title: String, supporting: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (supporting != null) Text(supporting, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
