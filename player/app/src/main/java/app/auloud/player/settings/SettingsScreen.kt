package app.auloud.player.settings

import androidx.compose.foundation.BorderStroke
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import app.auloud.player.ui.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.auloud.player.tts.buildEngineRegistry
import app.auloud.player.tts.eligibleLiveVoiceIds
import app.auloud.player.tts.measureLiveSpeeds
import app.auloud.player.tts.scanAppModelPacks
import app.auloud.player.R
import app.auloud.player.playback.formatSpeed
import app.auloud.player.playback.nextSpeed
import app.auloud.player.ui.AuloudListRow
import app.auloud.player.ui.AuloudTopAppBar
import app.auloud.player.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.auloud.player.BuildConfig
import app.auloud.player.battery.BatteryPromptDialog
import app.auloud.player.battery.BatterySettingsIntents
import app.auloud.player.battery.PrefsBatteryPromptStore
import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.Manifest
import app.auloud.player.reader.ReaderFontSize
import app.auloud.player.render.AndroidAudioEncoder
import app.auloud.player.render.BeepSelfCheck
import app.auloud.player.storage.WatchFolder
import app.auloud.player.storage.WatchFolders
import app.auloud.player.storage.BooksRootResolver
import app.auloud.player.tts.AudioTrackAudioPlayer
import app.auloud.player.tts.AndroidSystemTtsDriver
import app.auloud.player.tts.ModelPack
import app.auloud.player.tts.ModelPacks
import app.auloud.player.tts.PrefsTtsStore
import app.auloud.player.tts.SystemTtsAdapter
import app.auloud.player.tts.TtsVoice
import app.auloud.player.tts.VoiceAuditionScreen
import app.auloud.player.tts.VoiceAuditionViewModel
import app.auloud.player.tts.VoiceAppIntents
import app.auloud.player.tts.VoicePicker
import app.auloud.player.tts.detectKittenPack
import app.auloud.player.tts.releaseOffMain
import app.auloud.player.tts.voiceDisplayLabel
import java.io.File
import java.util.Locale

/**
 * WP8 minimal settings UI plus the WP3/WP5 refinement watch-folder list.
 *
 * Battery entry is unchanged (one entry, on-demand dialog). Watch folders:
 * the default shared-internal `/Auloud` plus user-picked folders (system
 * folder picker, SAF persistable grants). Adding launches the picker via
 * [onAddFolder]; removing drops the entry and rescans (host responsibility).
 * State stays hoisted: [folders] + callbacks in, no store access here, so
 * rows recompose narrowly on the slow Tab E.
 *
 * DEVICE-TEST (user on the Tab E): add internal `Auloud/`, the SD-card
 * `Auloud/`, and a nested folder; remove each; confirm rescan aggregates
 * books across the rest and permission prompts behave.
 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    folders: List<WatchFolder> = emptyList(),
    onAddFolder: () -> Unit = {},
    onRemoveFolder: (WatchFolder) -> Unit = {},
    onOpenSpike: () -> Unit = {},
    onOpenReceive: () -> Unit = {},
    themeMode: ThemeMode = ThemeMode.System,
    onThemeMode: (ThemeMode) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val batteryStore = remember(appContext) {
        PrefsBatteryPromptStore.fromContext(appContext)
    }
    var showBatteryDialog by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    var showVoices by remember { mutableStateOf(false) }
    // RA10: reader settings live in the shared prefs store (read once per
    // Settings visit; the reader re-reads on open, so changes apply then).
    val readerStore = remember(appContext) {
        PrefsReaderModeStore.fromContext(appContext)
    }
    var fontSize by remember { mutableStateOf(readerStore.fontSize()) }
    var keepScreenOn by remember { mutableStateOf(readerStore.keepScreenOn()) }
    var dialogueMarking by remember { mutableStateOf(readerStore.dialogueMarking()) }
    var speed by remember { mutableStateOf(readerStore.playbackSpeed()) }

    // System Back closes a nested screen first (registered after the host's handler, so it wins).
    BackHandler(enabled = showLicenses || showVoices) {
        showLicenses = false
        showVoices = false
    }
    if (showLicenses) {
        LicensesScreen(onBack = { showLicenses = false })
        return
    }
    if (showVoices) {
        VoiceAuditionHost(onBack = { showVoices = false })
        return
    }
    Column(modifier = modifier.fillMaxSize()) {
        AuloudTopAppBar(title = "Settings", onBack = onBack)
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Centered column, so rows are not stretched across a wide tablet.
            Column(
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                SettingsGroup("Playback") {
                    AuloudListRow(
                        label = "Default speed",
                        icon = R.drawable.ic_speed,
                        supporting = formatSpeed(speed),
                        modifier = Modifier.clickable {
                            val next = nextSpeed(speed)
                            readerStore.setPlaybackSpeed(next)
                            speed = next
                        }
                    )
                    GroupDivider()
                    AuloudListRow(
                        label = "Keep playing with the screen off",
                        icon = R.drawable.ic_battery,
                        supporting = "Keeps Auloud from being paused to save battery",
                        modifier = Modifier.clickable { showBatteryDialog = true }
                    )
                }
                SettingsGroup("Reading") {
                    AppearanceSection(themeMode = themeMode, onThemeMode = onThemeMode)
                    GroupDivider()
                    ReaderSettingsSection(
                        fontSize = fontSize,
                        onFontSize = {
                            readerStore.setFontSize(it)
                            fontSize = it
                        },
                        keepScreenOn = keepScreenOn,
                        onKeepScreenOn = {
                            readerStore.setKeepScreenOn(it)
                            keepScreenOn = it
                        },
                        dialogueMarking = dialogueMarking,
                        onDialogueMarking = {
                            readerStore.setDialogueMarking(it)
                            dialogueMarking = it
                        }
                    )
                }
                SettingsGroup("Voices") {
                    VoiceSettingsEntry(onChoose = { showVoices = true })
                    GroupDivider()
                    LiveVoiceSettings()
                    GroupDivider()
                    // KT2: problem rows share the scan roots (a second walk, same
                    // folders; both stay cheap enough for settings visits).
                    val modelRoots = remember(appContext) { modelPackRoots(appContext) }
                    ModelPacksSection(
                        packs = remember(modelRoots) { ModelPacks.scan(modelRoots) },
                        problems = remember(modelRoots) { ModelPacks.scanProblems(modelRoots) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                SettingsGroup("Library and storage") {
                    WatchFoldersSection(
                        folders = folders,
                        onAddFolder = onAddFolder,
                        onRemoveFolder = onRemoveFolder
                    )
                    GroupDivider()
                    AuloudListRow(
                        label = if (BuildConfig.FLAVOR == "full") "Receive books and voice packs" else "Receive books from your computer",
                        icon = R.drawable.ic_wifi,
                        supporting = "Use a pairing code on your local Wi-Fi network",
                        modifier = Modifier.clickable(onClick = onOpenReceive)
                    )
                }
                SettingsGroup("About") {
                    AuloudListRow(
                        label = "Licenses",
                        supporting = "Open-source licenses for libraries and voices",
                        modifier = Modifier.clickable { showLicenses = true }
                    )
                    GroupDivider()
                    // PDF2: visible build identity, so a device report can name the
                    // exact build under test (wrong-build confusion cost us a cycle).
                    AuloudListRow(
                        label = "Version ${BuildConfig.VERSION_NAME}",
                        supporting = "Build ${BuildConfig.VERSION_CODE}"
                    )
                }
                // RA0 throwaway: debug builds only, deleted with the spike screen.
                // CP8: gated through isReaderPreviewAvailable so the entry (and the
                // screen behind it) is unreachable in release builds.
                if (isReaderPreviewAvailable(BuildConfig.DEBUG)) {
                    SettingsGroup("Developer") {
                        AuloudListRow(
                            label = "Reader preview",
                            icon = R.drawable.ic_code,
                            supporting = "Check the reader look without playing a book",
                            modifier = Modifier.clickable(onClick = onOpenSpike)
                        )
                    }
                }
            }
        }
    }

    if (showBatteryDialog) {
        BatteryPromptDialog(
            onOpenSettings = {
                batteryStore.markShown()
                showBatteryDialog = false
                BatterySettingsIntents.openBatterySettings(appContext)
            },
            onDismiss = {
                batteryStore.markShown()
                showBatteryDialog = false
            }
        )
    }
}

/** Watch-folder list: a hint, a row per folder (path as supporting text) plus an add row. */
@Composable
private fun WatchFoldersSection(
    folders: List<WatchFolder>,
    onAddFolder: () -> Unit,
    onRemoveFolder: (WatchFolder) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = if (folders.isEmpty()) {
                "No folders yet. Add one to get started."
            } else {
                "Auloud looks for books in these folders."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
        )
        for (folder in folders) {
            // Decoded detail (`/storage/...` path or `primary:Auloud/...`
            // grant label): raw `content://` URIs and `<tree>|<rel>` tokens
            // must never render here.
            GroupDivider()
            AuloudListRow(
                label = WatchFolders.displayName(folder),
                icon = R.drawable.ic_folder,
                supporting = when (folder) {
                    is WatchFolder.FilePath -> folder.path
                    is WatchFolder.TreeUri ->
                        WatchFolders.treeDocumentLabel(folder.uriString)
                },
                trailing = { TextButton(onClick = { onRemoveFolder(folder) }) { Text("Remove") } }
            )
        }
        GroupDivider()
        AuloudListRow(
            label = "Add folder",
            icon = R.drawable.ic_add,
            modifier = Modifier.clickable(onClick = onAddFolder)
        )
    }
}

/** A section: header text above a flat rounded container (no elevation). */
@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, bottom = 8.dp)
        )
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(content = content)
        }
    }
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

/** RD1: theme choice. System follows the device's light or dark setting. */
@Composable
private fun AppearanceSection(
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val modes = ThemeMode.values()
    ChoiceRow("Appearance", modes.map { it.name }, modes.indexOf(themeMode), { onThemeMode(modes[it]) }, modifier)
}

/** A label above a segmented choice (48 dp segments). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceRow(
    label: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier.padding(16.dp)) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(8.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { i, text ->
                SegmentedButton(
                    selected = i == selected,
                    onClick = { onSelect(i) },
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text(text) }
            }
        }
    }
}

/** A list row with a trailing Switch; the whole row toggles. */
@Composable
private fun SwitchRow(
    label: String,
    supporting: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit
) {
    AuloudListRow(
        label = label,
        supporting = supporting,
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChecked),
        trailing = { Switch(checked = checked, onCheckedChange = null) }
    )
}

/** RA10: reader font size + keep-screen-on (persisted global settings). */
@Composable
private fun ReaderSettingsSection(
    fontSize: ReaderFontSize,
    onFontSize: (ReaderFontSize) -> Unit,
    keepScreenOn: Boolean,
    onKeepScreenOn: (Boolean) -> Unit,
    dialogueMarking: Boolean,
    onDialogueMarking: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val sizes = listOf("Small" to ReaderFontSize.Small, "Medium" to ReaderFontSize.Medium, "Large" to ReaderFontSize.Large, "Huge" to ReaderFontSize.ExtraLarge)
    Column(modifier = modifier) {
        ChoiceRow("Font size", sizes.map { it.first }, sizes.indexOfFirst { it.second == fontSize }, { onFontSize(sizes[it].second) })
        GroupDivider()
        SwitchRow(
            label = "Keep screen on while reading",
            supporting = "Applies while the text is showing.",
            checked = keepScreenOn,
            onChecked = onKeepScreenOn
        )
        GroupDivider()
        SwitchRow(
            label = "Mark dialogue in color",
            supporting = "Dialogue sentences draw in the accent color.",
            checked = dialogueMarking,
            onChecked = onDialogueMarking
        )
    }
}

/** PW7a: sideloaded model packs (files only; engine binding is PW7b). */
@Composable
private fun ModelPacksSection(
    packs: List<ModelPack>,
    problems: List<ModelPacks.PackProblem> = emptyList(),
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.padding(16.dp)) {
        Text(
            text = "Model packs",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(4.dp))
        // KT2 review: pack validation runs once per pack list (removable
        // storage stalls the main thread; never per recomposition).
        val kittenByDir = remember(packs) {
            packs.associate { it.dirPath to detectKittenPack(File(it.dirPath)) }
        }
        if (packs.isEmpty() && problems.isEmpty()) {
            Text(
                text = if (BuildConfig.FLAVOR == "full") {
                    "Open Choose voices to download and install Balanced or High. You can also receive packs over Wi-Fi."
                } else "Install the Full app to use Piper and Kitten voices.",
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            packs.forEach { pack ->
                // KT2: Kitten folders read as voice counts (their `.onnx`
                // stem is the shared model file, not a voice); other packs
                // keep the stem listing.
                val kitten = kittenByDir[pack.dirPath]
                Text(
                    text = pack.label,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = if (kitten != null) {
                        "${kitten.speakerCount} Kitten ${if (kitten.speakerCount == 1) "voice" else "voices"}, "
                    } else {
                        "${pack.voices.size} ${if (pack.voices.size == 1) "voice" else "voices"}, "
                    } + "%.1f MB".format(pack.bytesTotal / 1048576.0),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = if (kitten != null) {
                        "kitten:0..${kitten.speakerCount - 1} (user-supplied pack)"
                    } else {
                        pack.voices.joinToString(", ")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
            }
            // KT2: incomplete attempts with the missing piece, so a bad
            // copy reads as a fixable row instead of silence.
            problems.forEach { problem ->
                Text(
                    text = problem.label,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "Incomplete pack: ${problem.reason}. " +
                        "Fix the folder with a file manager.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

private fun modelPackRoots(appContext: android.content.Context): List<java.io.File> {
    return try {
        val internal = java.io.File(BooksRootResolver.defaultBooksRoot(appContext))
        val removable = try {
            BooksRootResolver.findRemovableRoot(appContext)
        } catch (_: Exception) {
            null
        }
        ModelPacks.roots(internal, removable)
    } catch (_: Exception) {
        emptyList()
    }
}

/** PW8: narrator/dialogue voices entry (pushes the audition screen). */
@Composable
private fun VoiceSettingsEntry(onChoose: () -> Unit) {
    val context = LocalContext.current
    AuloudListRow(
        label = "Choose voices",
        icon = R.drawable.ic_record_voice,
        supporting = "Voice quality, narrator and dialogue samples",
        modifier = Modifier.clickable(onClick = onChoose)
    )
    GroupDivider()
    // D-220: more voices come from Android voice apps, not an in-app download.
    AuloudListRow(
        label = "Get Google voices",
        icon = R.drawable.ic_add,
        supporting = "Install a voice app such as Google Speech Services",
        modifier = Modifier.clickable { VoiceAppIntents.openGoogleTtsListing(context) }
    )
    GroupDivider()
    AuloudListRow(
        label = "Android voice settings",
        icon = R.drawable.ic_settings,
        supporting = "Pick the voice app Android uses",
        modifier = Modifier.clickable { VoiceAppIntents.openTtsSettings(context) }
    )
}

@Composable
private fun LiveVoiceSettings() {
    val appContext = LocalContext.current.applicationContext
    val store = remember(appContext) { PrefsTtsStore.fromContext(appContext) }
    var setting by remember(store) { mutableStateOf(store.liveDialogueVoices()) }

    SwitchRow(
        label = "Three live voices (experimental)",
        supporting = if (setting.enabled) {
            "Android TTS uses separate male and female dialogue voices. Neural playback uses the book's dialogue voice."
        } else {
            "Narrator + Dialogue (default)."
        },
        checked = setting.enabled,
        onChecked = { enabled ->
            setting = setting.copy(enabled = enabled)
            store.setLiveDialogueVoices(setting)
        },
    )
    if (!setting.enabled) return

    var voices by remember(appContext) { mutableStateOf<List<TtsVoice>?>(null) }
    var favorites by remember(store) { mutableStateOf(store.favoriteVoiceIds()) }
    val setFavorite: (String, Boolean) -> Unit = { id, favorite ->
        store.setVoiceFavorite(id, favorite)
        favorites = store.favoriteVoiceIds()
    }
    LaunchedEffect(appContext) {
        voices = withContext(Dispatchers.IO) {
            val driver = AndroidSystemTtsDriver(appContext)
            try {
                var waited = 0
                while (!driver.isReady && waited < 5_000) {
                    delay(100L)
                    waited += 100
                }
                SystemTtsAdapter(driver, appContext.cacheDir).voices()
                    .filter { voice -> voice.localeTag?.let { Locale.forLanguageTag(it).language } == "en" }
                    .sortedBy { it.id }
            } finally {
                driver.shutdown()
            }
        }
    }

    GroupDivider()
    LiveVoicePicker("Male Dialogue", setting.maleVoiceId, voices, favorites, setFavorite) { id ->
        setting = setting.copy(maleVoiceId = id)
        store.setLiveDialogueVoices(setting)
    }
    GroupDivider()
    LiveVoicePicker("Female Dialogue", setting.femaleVoiceId, voices, favorites, setFavorite) { id ->
        setting = setting.copy(femaleVoiceId = id)
        store.setLiveDialogueVoices(setting)
    }
}

@Composable
private fun LiveVoicePicker(
    label: String,
    voiceId: String,
    voices: List<TtsVoice>?,
    favorites: Set<String>,
    onSetFavorite: (String, Boolean) -> Unit,
    onSelect: (String) -> Unit,
) {
    val choices = voices.orEmpty()
    val selected = choices.firstOrNull { it.id == voiceId }
    val supporting = when {
        voices == null -> "Loading offline Android voices..."
        selected != null -> voiceDisplayLabel(selected.id, selected.localeTag, choices)
        voiceId.isNotEmpty() -> "Voice unavailable. Using Dialogue."
        choices.isEmpty() -> "No offline English voices available. Using Dialogue."
        else -> "Using Dialogue"
    }
    VoicePicker(
        label = label,
        supporting = supporting,
        voices = choices,
        favoriteVoiceIds = favorites,
        onSetVoiceFavorite = onSetFavorite,
        enabled = choices.isNotEmpty() || voiceId.isNotEmpty(),
        clearLabel = "Use Dialogue",
        onSelect = onSelect,
    )
}

/**
 * PW8: audition host — builds the TTS graph by hand (P3) and tears it
 * down on dispose. The driver starts the system TTS service async;
 * [VoiceAuditionViewModel.refresh] picks up voices when it reports
 * ready (the screen shows the empty state until then).
 */
@Composable
private fun VoiceAuditionHost(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    var discovered by remember(appContext) { mutableStateOf<List<ModelPack>?>(null) }
    LaunchedEffect(appContext) {
        discovered = withContext(Dispatchers.IO) { scanAppModelPacks(appContext) }
    }
    val localPacks = discovered
    if (localPacks == null) {
        Column(modifier) {
            AuloudTopAppBar(title = "Voices", onBack = onBack)
            Text("Finding installed voices...", modifier = Modifier.padding(16.dp))
        }
        return
    }
    val engines = remember(appContext, localPacks) {
        buildEngineRegistry(
            scratchDir = File(appContext.cacheDir, "tts-audition"),
            driverFactory = { AndroidSystemTtsDriver(appContext) },
            packsOf = { localPacks },
            debug = BuildConfig.DEBUG
        )
    }
    val viewModel = remember(engines) {
        val store = PrefsTtsStore.fromContext(appContext)
        VoiceAuditionViewModel(
            engines.registry, store, AudioTrackAudioPlayer(),
            defaultSystemVoice = { engines.driver.defaultVoiceName()?.let { "system:$it" } }
        )
    }
    DisposableEffect(viewModel) {
        onDispose {
            viewModel.clear()
            releaseOffMain { engines.release() }
        }
    }
    val state by viewModel.state.collectAsState()
    // RN10: minimal beep self-check trigger (debug only; the card hides
    // in release). Runs the real RN4+RN5+RN6 chain on IO and reports the
    // bundle path plus validation, for the RN11 offset measurement.
    var beepStatus by remember { mutableStateOf<String?>(null) }
    var beepRunning by remember { mutableStateOf(false) }
    val voiceScope = rememberCoroutineScope()
    var checkingSpeed by remember { mutableStateOf(false) }
    LaunchedEffect(viewModel) {
        val ids = withContext(Dispatchers.IO) { eligibleLiveVoiceIds(localPacks) }
        viewModel.updateLiveVoices(ids)
    }
    LaunchedEffect(engines.driver) {
        repeat(100) {
            if (engines.driver.isReady) {
                viewModel.refresh()
                return@LaunchedEffect
            }
            delay(100)
        }
    }
    VoiceAuditionScreen(
        state = state,
        packControls = {
            VoiceDownloads(
                state.options.liveIds,
                enabled = !checkingSpeed && !state.checkingPacks && state.previewingRole == null && !state.calibrating
            ) {
                discovered = withContext(Dispatchers.IO) { scanAppModelPacks(appContext) }
            }
        },
        onBack = onBack,
        onSelectTier = viewModel::selectTier,
        checkingSpeed = checkingSpeed,
        onCheckSpeed = {
            if (!checkingSpeed) {
                checkingSpeed = true
                voiceScope.launch {
                    try {
                        val (ids, speeds) = withContext(Dispatchers.IO) {
                            val packs = scanAppModelPacks(appContext)
                            val ids = eligibleLiveVoiceIds(packs)
                            ids to measureLiveSpeeds(packs, ids)
                        }
                        viewModel.updateLiveVoices(ids)
                        viewModel.applySpeedCheck(speeds)
                    } finally {
                        checkingSpeed = false
                    }
                }
            }
        },
        onSelectEngine = viewModel::selectEngine,
        onSelectVoice = viewModel::selectVoice,
        onSetVoiceFavorite = viewModel::setVoiceFavorite,
        onSetSpeed = viewModel::setSpeed,
        onPreview = viewModel::preview,
        onStop = viewModel::stop,
        onCalibrateLevels = viewModel::calibrateLevels,
        modifier = modifier,
        beepCheckAvailable = isBeepSelfCheckAvailable(BuildConfig.DEBUG),
        beepStatus = beepStatus,
        onRunBeepCheck = {
            if (!beepRunning) {
                beepRunning = true
                beepStatus = "Rendering beep chapter..."
                voiceScope.launch {
                    beepStatus = withContext(Dispatchers.IO) {
                        runBeepCheck(appContext)
                    }
                    beepRunning = false
                }
            }
        }
    )
}

/**
 * RN10: debug beep render behind the voice-lab card (IO thread only).
 *
 * Renders the 4-tone test chapter through the real RN4 spool plus RN5
 * assembly plus the platform RN6 encoder into a bundle dir under cache,
 * writes the manifest plus chapter JSON next to the audio, and
 * re-validates the files on disk. Returns one status line for the card.
 * Only reachable from the debug-gated card; the [BeepSelfCheck] gate
 * refuses release builds as well.
 */
private suspend fun runBeepCheck(appContext: android.content.Context): String {
    try {
        val outDir = File(appContext.cacheDir, "beep-check")
        val spoolDir = File(appContext.cacheDir, "beep-spool")
        try {
            outDir.deleteRecursively()
        } catch (_: Exception) {
        }
        try {
            spoolDir.deleteRecursively()
        } catch (_: Exception) {
        }
        val audioPath = File(outDir, BeepSelfCheck.CHAPTER_AUDIO_PATH).absolutePath
        val encoder = try {
            AndroidAudioEncoder(
                chapterNumber = BeepSelfCheck.CHAPTER_NUMBER,
                finalPath = audioPath
            )
        } catch (e: Exception) {
            return "Beep check failed: ${e.message}"
        }
        val outcome = try {
            BeepSelfCheck.run(
                spoolDir = spoolDir.absolutePath,
                spoolIo = app.auloud.player.render.JavaFileSpoolIo(),
                readSpoolBytes = { fileName -> File(spoolDir, fileName).readBytes() },
                encoder = encoder,
                isDebugBuild = BuildConfig.DEBUG
            )
        } catch (e: Exception) {
            try {
                encoder.abort()
            } catch (_: Exception) {
            }
            return "Beep check failed: ${e.message}"
        }
        if (outcome !is BeepSelfCheck.Outcome.Success) {
            return "Beep check failed: ${(outcome as BeepSelfCheck.Outcome.Failure).reason}"
        }
        val bundle = outcome.bundle
        try {
            val textFile = File(outDir, BeepSelfCheck.CHAPTER_TEXT_PATH)
            textFile.parentFile?.mkdirs()
            textFile.writeText(bundle.chapterJson, Charsets.UTF_8)
            val manifestFile = File(outDir, "manifest.json")
            manifestFile.writeText(
                BundleParser.json.encodeToString(Manifest.serializer(), bundle.manifest),
                Charsets.UTF_8
            )
        } catch (e: Exception) {
            return "Beep check failed: cannot write bundle (${e.message})"
        }
        val diskErrors = try {
            BundleValidator.validateBundle(outDir)
        } catch (e: Exception) {
            return "Beep check failed: disk validation crashed (${e.message})"
        }
        if (bundle.validationErrors.isNotEmpty() || diskErrors.isNotEmpty()) {
            val first = (bundle.validationErrors + diskErrors).first()
            return "Beep chapter rendered but invalid: $first"
        }
        val starts = bundle.timings.joinToString(", ") { it.startMs.toString() }
        return "Beep chapter ok: ${bundle.timings.size} tones at $starts ms, " +
            "duration ${bundle.durationMs} ms, audio $audioPath"
    } catch (e: Exception) {
        return "Beep check failed: ${e.message}"
    }
}
