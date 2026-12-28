package app.auloud.player.playback

import android.util.Log
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.Manifest
import app.auloud.player.reader.isDialogueSpeaker
import app.auloud.player.render.AssemblyMath
import app.auloud.player.render.RerenderFirstRender
import app.auloud.player.settings.debugLog
import app.auloud.player.storage.BundleStorage
import app.auloud.player.tts.BookVoices
import app.auloud.player.tts.LiveDialogueVoices
import app.auloud.player.tts.StreamLeveling
import app.auloud.player.tts.StreamSentence
import app.auloud.player.tts.StreamTtsDriver
import app.auloud.player.tts.TtsRole
import app.auloud.player.tts.TtsVoiceStore
import app.auloud.player.tts.VoiceOptions
import kotlinx.coroutines.delay

internal data class BuiltStream(
    val driver: StreamTtsDriver,
    val input: StreamChapterInput,
    val selection: StreamSelection? = null,
)

internal sealed interface PdfStreamBuildResult {
    data class Ready(val built: BuiltStream) : PdfStreamBuildResult
    data class Refused(val message: String) : PdfStreamBuildResult
}

/** A refusal publishes its message to the notice channel and yields null. */
internal fun refuseStream(message: String): Nothing? {
    Log.w("AuloudPlayback", "stream refused: $message")
    SkipNoticeMonitor.publish(message)
    return null
}

internal data class StreamSelection(
    val voices: BookVoices,
    val overrides: LiveDialogueVoices?,
) {
    companion object {
        fun read(manifest: Manifest, store: TtsVoiceStore): StreamSelection {
            val voices = RerenderFirstRender.readBookVoices(manifest, store)
            val system = usesSystemVoices(voices)
            return StreamSelection(voices, if (system) store.liveDialogueVoices() else null)
        }

        fun readGlobal(store: TtsVoiceStore): StreamSelection {
            val voices = BookVoices.firstRenderCopy(store)
            val system = usesSystemVoices(voices)
            return StreamSelection(voices, if (system) LiveDialogueVoices() else null)
        }

        private fun usesSystemVoices(voices: BookVoices): Boolean =
            listOf(voices.narratorVoiceId, voices.resolvedDialogueVoiceId()).all {
                it.isBlank() || StreamRoute.systemVoiceNameOrNull(it) != null
            }
    }
}

internal class StreamChapterBuilder(
    private val storage: BundleStorage,
    private val voiceStore: () -> TtsVoiceStore,
    private val driverFactory: () -> StreamTtsDriver,
    private val readyWaitMs: Int = 5_000,
    private val neuralFactory: (String?, String, String) -> StreamTtsDriver? = { _, _, _ -> null },
) {
    suspend fun build(
        bundlePath: String,
        manifest: Manifest,
        chapterPos: Int,
        startSid: Int?,
    ): BuiltStream? {
        val ordered = manifest.chapters.sortedBy { it.index }
        val chapter = ordered.getOrNull(chapterPos)
            ?: return refuseStream("stream unavailable (unknown chapter)")
        val text = ChapterTextLoader.load(
            storage,
            BundleValidator.safeJoin(bundlePath, chapter.text)
                ?: return refuseStream("stream unavailable (chapter text path unsafe)")
        ).getOrNull() ?: return refuseStream("stream unavailable (chapter text unreadable)")
        val sentences = mutableListOf<StreamSentence>()
        val pauses = mutableMapOf<Int, Long>()
        text.blocks.forEach { block ->
            block.sentences.forEachIndexed { index, sentence ->
                if (sentence.text.isBlank()) return@forEachIndexed
                val role = if (isDialogueSpeaker(sentence.speaker)) {
                    TtsRole.Dialogue
                } else {
                    TtsRole.Narrator
                }
                sentences += StreamSentence(sentence.sid, sentence.text, role)
                val pauseMs = try {
                    AssemblyMath.pauseAfterSentence(block.type, index == block.sentences.size - 1)
                } catch (_: IllegalArgumentException) {
                    0
                }
                if (pauseMs > 0) pauses[sentence.sid] = pauseMs.toLong()
            }
        }
        if (sentences.isEmpty()) return refuseStream("stream unavailable (no sentences)")
        val store = voiceStore()
        val selection = try {
            StreamSelection.read(manifest, store)
        } catch (_: Exception) {
            return refuseStream("stream unavailable (voice settings unreadable)")
        }
        val result = buildWithSelection(
            store = store,
            selection = selection,
            sentences = sentences,
            pauses = pauses,
            startSid = startSid,
            title = text.title.ifBlank { chapter.title },
            bookTitle = manifest.title,
            speechCacheBookId = manifest.id,
            canFallback = store.voiceTier() != null && BookVoices.usesGlobalPair(manifest),
            refusalMessage =
                "Live speech needs Android voices, Piper (Lessac or Joe) or Kitten Nano FP32 for both roles. " +
                    "Choose voices or render this chapter.",
            voiceOverrides = { installed, dialogue ->
                selection.overrides?.let {
                    liveDialogueOverrides(text.blocks, it, installed, dialogue)
                }.orEmpty()
            },
        )
        return when (result) {
            is PdfStreamBuildResult.Ready -> result.built
            is PdfStreamBuildResult.Refused -> refuseStream(result.message)
        }
    }

    suspend fun buildPdf(
        page: PdfSpeechPage,
        pageNumber: Int,
        pageCount: Int,
        startSid: Int?,
    ): PdfStreamBuildResult {
        val sentences = page.sentences.filter { it.text.isNotBlank() }
        if (sentences.isEmpty()) {
            return PdfStreamBuildResult.Refused("No readable text on page $pageNumber.")
        }
        val store = voiceStore()
        val selection = try {
            StreamSelection.readGlobal(store)
        } catch (_: Exception) {
            return PdfStreamBuildResult.Refused("stream unavailable (voice settings unreadable)")
        }
        val pauses = sentences.associate { it.sid to AssemblyMath.PAUSE_SENTENCE_MS.toLong() }
        val title = if (pageCount > 0) "Page $pageNumber of $pageCount" else "Page $pageNumber"
        return buildWithSelection(
            store = store,
            selection = selection,
            sentences = sentences,
            pauses = pauses,
            startSid = startSid,
            title = title,
            bookTitle = PDF_PREVIEW_TITLE,
            speechCacheBookId = null,
            canFallback = store.voiceTier() != null,
            refusalMessage =
                "Live speech needs Android voices, Piper (Lessac or Joe) or Kitten Nano FP32 for both roles. " +
                    "Choose voices in Settings.",
            voiceOverrides = { _, _ -> emptyMap() },
        )
    }

    private suspend fun buildWithSelection(
        store: TtsVoiceStore,
        selection: StreamSelection,
        sentences: List<StreamSentence>,
        pauses: Map<Int, Long>,
        startSid: Int?,
        title: String,
        bookTitle: String,
        speechCacheBookId: String?,
        canFallback: Boolean,
        refusalMessage: String,
        voiceOverrides: (installed: Set<String>, dialogue: String) -> Map<Int, String>,
    ): PdfStreamBuildResult {
        val voices = selection.voices
        val narratorId = voices.narratorVoiceId
        val dialogueId = voices.resolvedDialogueVoiceId()
        val slow = store.measuredSpeeds().any { (tier, speed) ->
            narratorId.startsWith("${tier.engine}:") && speed < VoiceOptions.MIN_SPEED
        }
        val neural = if (selection.overrides == null && !slow) {
            neuralFactory(speechCacheBookId, narratorId, dialogueId)
        } else {
            null
        }
        if (selection.overrides == null && neural == null && !canFallback) {
            return PdfStreamBuildResult.Refused(refusalMessage)
        }
        val driver = neural ?: driverFactory()
        var transferred = false
        try {
            val interval = if (neural == null) 10 else 100
            var waited = 0
            while (!driver.isReady && waited < readyWaitMs) {
                delay(interval.toLong())
                waited += interval
            }
            debugLog("AuloudPlayback") { "stream tts ready=${driver.isReady} after ${waited}ms" }
            val installed = driver.offlineVoiceNames()
            val default = driver.defaultVoiceName()
            fun resolve(id: String): String? =
                if (neural != null) id else StreamRoute.streamVoiceNameOrDefault(id, default)
            var narrator = resolve(narratorId)
            var dialogue = resolve(dialogueId)
            if (narrator !in installed || dialogue !in installed) {
                if (!canFallback || neural != null || default == null || default !in installed) {
                    return PdfStreamBuildResult.Refused("stream unavailable (no offline system voice)")
                }
                narrator = default
                dialogue = default
                SkipNoticeMonitor.publish("Saved voice unavailable. Using the offline Android voice.")
            }
            if (narrator == null || dialogue == null) {
                return PdfStreamBuildResult.Refused("No offline voice available")
            }
            val firstSid = sentences.firstOrNull { it.sid == startSid }?.sid
                ?: sentences.first().sid
            return PdfStreamBuildResult.Ready(
                BuiltStream(
                    driver,
                    StreamChapterInput(
                        sentences = sentences,
                        startSid = firstSid,
                        voiceNames = mapOf(TtsRole.Narrator to narrator, TtsRole.Dialogue to dialogue),
                        speeds = mapOf(
                            TtsRole.Narrator to voices.narratorSpeed,
                            TtsRole.Dialogue to voices.dialogueSpeed
                        ),
                        // ST6: stored level match when the pair still uses the
                        // measured voices, else full (recalibrate after changes).
                        volumes = StreamLeveling.volumesFor(
                            currentVoices = mapOf(
                                TtsRole.Narrator to if (neural == null) "system:$narrator" else narrator,
                                TtsRole.Dialogue to if (neural == null) "system:$dialogue" else dialogue
                            ),
                            calibratedVoices = mapOf(
                                TtsRole.Narrator to store.streamVolumeVoice(TtsRole.Narrator),
                                TtsRole.Dialogue to store.streamVolumeVoice(TtsRole.Dialogue)
                            ),
                            calibratedVolumes = mapOf(
                                TtsRole.Narrator to store.streamVolume(TtsRole.Narrator),
                                TtsRole.Dialogue to store.streamVolume(TtsRole.Dialogue)
                            )
                        ),
                        pausesAfterSid = pauses,
                        title = title,
                        bookTitle = bookTitle,
                        voiceOverrides = voiceOverrides(installed, dialogue),
                    ),
                    selection,
                )
            ).also { transferred = true }
        } finally {
            if (!transferred) runCatching { driver.shutdown() }
        }
    }

    private companion object {
        private const val PDF_PREVIEW_TITLE = "PDF preview"
    }
}
