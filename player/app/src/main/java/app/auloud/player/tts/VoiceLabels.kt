package app.auloud.player.tts

import java.util.Locale

private val ID_LOCALE = Regex("^([a-z]{2,3})-([a-z]{2})(?:-|$)")
private val SKIPPED_SEGMENTS = setOf("x", "local", "network", "language")

/**
 * RD9a: a friendly name for a voice id. An "engine:" prefix is dropped. The
 * locale comes from [localeTag], else from an Android-style id such as
 * "en-us-x-iom-local". The label is the language name plus the id's last
 * segment after that locale, upper case ("English (United States) SFG"),
 * without local/network/language noise. Ids with no known locale come back
 * without the prefix.
 */
fun voiceLabel(id: String, localeTag: String?): String {
    val (language, tail) = voiceParts(id, localeTag) ?: return id.substringAfter(':')
    return if (tail == null) language else "$language $tail"
}

/**
 * RD14: the label shown in voice lists. The plain locale name alone, with the
 * short code (IOM) added only when another voice in [peers] has the same
 * locale, so two voices never look identical.
 */
fun voiceDisplayLabel(id: String, localeTag: String?, peers: List<TtsVoice>): String {
    if (id == JOE_MEDIUM.voiceId) return "Joe (US, deep male)"
    val (language, _) = voiceParts(id, localeTag) ?: return id.substringAfter(':')
    val clash = peers.count { it.id != id && voiceParts(it.id, it.localeTag)?.first == language } > 0
    return if (clash) voiceLabel(id, localeTag) else language
}

/** RD14: plain engine names for the engine pickers (never the raw namespace). */
fun engineDisplayName(namespace: String): String = when (namespace) {
    "system" -> "Android voices"
    "piper" -> "Piper voices"
    "kitten" -> "Kitten voices"
    "beep" -> "Test beep"
    else -> namespace
}

/** RD14: the debug "beep" engine is a test tool; release builds hide it. */
fun visibleEngines(namespaces: List<String>, debug: Boolean): List<String> =
    if (debug) namespaces else namespaces.filter { it != "beep" }

/** Language name and the id's short code, or null when the id has no known locale. */
private fun voiceParts(id: String, localeTag: String?): Pair<String, String?>? {
    val bare = id.substringAfter(':')
    val match = ID_LOCALE.find(bare.lowercase(Locale.US))
    val locale = when {
        localeTag != null -> Locale.forLanguageTag(localeTag)
        match != null -> Locale(match.groupValues[1], match.groupValues[2].uppercase(Locale.US))
        else -> return null
    }
    val language = locale.getDisplayName(Locale.US)
    val rest = if (match != null) bare.substring(match.value.length) else bare.takeIf { '-' in it }.orEmpty()
    val tail = rest.split('-')
        .lastOrNull { it.isNotEmpty() && it.lowercase(Locale.US) !in SKIPPED_SEGMENTS }
        ?.uppercase(Locale.US)
    return language to tail
}
