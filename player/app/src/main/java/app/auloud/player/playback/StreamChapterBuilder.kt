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
import app.auloud.player.tts.StreamLeveling
import app.auloud.player.tts.StreamSentence
import app.auloud.player.tts.StreamTtsDriver
import app.auloud.player.tts.TtsRole
import app.auloud.player.tts.TtsVoiceStore
import kotlinx.coroutines.delay

internal data class BuiltStream(
    val driver: StreamTtsDriver,
    val input: StreamChapterInput,
)

/** A refusal publishes its message to the notice channel and yields null. */
internal fun refuseStream(message: String): Nothing? {
    Log.w("AuloudPlayback", "stream refused: $message")
    SkipNoticeMonitor.publish(message)
    return null
}

/**
 * ST4: the blocking half of a stream start, moved out of [PlaybackService]
 * unchanged. Dependencies come in as constructor values so the refusal
 * paths are JVM-testable.
 */
internal class StreamChapterBuilder(
    private val storage: BundleStorage,
    private val voiceStore: () -> TtsVoiceStore,
    private val driverFactory: () -> StreamTtsDriver,
    private val readyWaitMs: Int = 5_000,
) {
    /**
     * Blocking stream build (IO): text, sentences with roles, rendered-rule
     * pauses, system role voices, ready offline driver. Null means refused
     * (message already published). ST6 calibrates [volumes]; until then
     * roles play full.
     */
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
        val voices = try {
            RerenderFirstRender.readBookVoices(manifest, store)
        } catch (_: Exception) {
            null
        } ?: return refuseStream("stream unavailable (voice settings unreadable)")
        val driver = driverFactory()
        var waited = 0
        while (!driver.isReady && waited < readyWaitMs) {
            delay(100L)
            waited += 100
        }
        debugLog("AuloudPlayback") { "stream tts ready=${driver.isReady} after ${waited}ms" }
        // ST7-fix: blank voice ids (never chosen) fall back to the engine
        // default, so "Listen now" works out of the box; non-system ids
        // still refuse.
        val narrator = StreamRoute.streamVoiceNameOrDefault(
            voices.narratorVoiceId, driver.defaultVoiceName()
        ) ?: run {
            try {
                driver.shutdown()
            } catch (_: Exception) {
            }
            return refuseStream("streaming needs a system voice")
        }
        val dialogue = StreamRoute.streamVoiceNameOrDefault(
            voices.resolvedDialogueVoiceId(), driver.defaultVoiceName()
        ) ?: run {
            try {
                driver.shutdown()
            } catch (_: Exception) {
            }
            return refuseStream("streaming needs a system voice")
        }
        val installed = driver.offlineVoiceNames()
        if (narrator !in installed || dialogue !in installed) {
            try {
                driver.shutdown()
            } catch (_: Exception) {
            }
            return refuseStream("stream unavailable (no offline system voice)")
        }
        val firstSid = sentences.firstOrNull { it.sid == startSid }?.sid
            ?: sentences.first().sid
        return BuiltStream(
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
                        TtsRole.Narrator to voices.narratorVoiceId,
                        TtsRole.Dialogue to voices.resolvedDialogueVoiceId()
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
                title = text.title.ifBlank { chapter.title },
                bookTitle = manifest.title,
                voiceOverrides = liveDialogueOverrides(text.blocks, store.liveDialogueVoices(), installed, dialogue),
            )
        )
    }
}
