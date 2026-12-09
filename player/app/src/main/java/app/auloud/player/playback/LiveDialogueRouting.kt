package app.auloud.player.playback

import app.auloud.player.bundle.Block
import app.auloud.player.reader.isDialogueSpeaker
import app.auloud.player.tts.LiveDialogueVoices

private val quoteEnds = mapOf('"' to '"', '“' to '”', '‘' to '’', '\'' to '\'')
private const val speechTag = "(he|she)\\s+(said|asked|replied|whispered|shouted)"
private val leadingTag = Regex("^$speechTag\\s*[:,]$", RegexOption.IGNORE_CASE)
private val trailingTag = Regex("^[, ]*$speechTag(?=[,.!?;:]|$)", RegexOption.IGNORE_CASE)

internal fun liveDialogueOverrides(
    blocks: List<Block>, settings: LiveDialogueVoices, installed: Set<String>, fallback: String,
): Map<Int, String> {
    if (!settings.enabled) return emptyMap()
    val male = StreamRoute.systemVoiceNameOrNull(settings.maleVoiceId)?.takeIf { it in installed && it != fallback }
    val female = StreamRoute.systemVoiceNameOrNull(settings.femaleVoiceId)?.takeIf { it in installed && it != fallback }
    if (male == null && female == null) return emptyMap()

    return buildMap {
        for (block in blocks) {
            val sentences = block.sentences
            var first = -1
            var closing: Char? = null
            for ((index, sentence) in sentences.withIndex()) {
                if (!isDialogueSpeaker(sentence.speaker)) {
                    first = -1
                    continue
                }
                val text = sentence.text.trim()
                text.firstOrNull()?.let(quoteEnds::get)?.let { close ->
                    first = index
                    closing = close
                }
                if (first < 0 || text.length < 2 || text.trimEnd(',', '.').lastOrNull() != closing) continue

                val before = sentences.getOrNull(first - 1)?.takeUnless { isDialogueSpeaker(it.speaker) }
                val after = sentences.getOrNull(index + 1)?.takeUnless { isDialogueSpeaker(it.speaker) }
                val leading = before?.let { leadingTag.find(it.text.trim())?.groupValues?.get(1)?.lowercase() }
                val trailing = after?.let { trailingTag.find(it.text.trim())?.groupValues?.get(1)?.lowercase() }
                if (leading == null || trailing == null || leading == trailing) {
                    val voice = when (leading ?: trailing) {
                        "he" -> male
                        "she" -> female
                        else -> null
                    }
                    if (voice != null) for (i in first..index) put(sentences[i].sid, voice)
                }
                first = -1
            }
        }
    }
}
