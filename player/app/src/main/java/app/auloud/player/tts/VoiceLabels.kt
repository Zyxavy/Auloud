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
    val bare = id.substringAfter(':')
    val match = ID_LOCALE.find(bare.lowercase(Locale.US))
    val locale = when {
        localeTag != null -> Locale.forLanguageTag(localeTag)
        match != null -> Locale(match.groupValues[1], match.groupValues[2].uppercase(Locale.US))
        else -> return bare
    }
    val language = locale.getDisplayName(Locale.US)
    val rest = if (match != null) bare.substring(match.value.length) else bare.takeIf { '-' in it }.orEmpty()
    val tail = rest.split('-')
        .lastOrNull { it.isNotEmpty() && it.lowercase(Locale.US) !in SKIPPED_SEGMENTS }
        ?.uppercase(Locale.US)
    return if (tail == null) language else "$language $tail"
}
