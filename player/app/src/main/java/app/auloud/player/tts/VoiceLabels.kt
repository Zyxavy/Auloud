package app.auloud.player.tts

import java.util.Locale

/**
 * RD9a: a friendly name for a voice id. With a locale tag: the language name
 * plus the id's last segment that is not local/network, upper case
 * ("English (United States) SFG"). Without a tag, or when the id has no
 * dashes to take a segment from, the id itself.
 */
fun voiceLabel(id: String, localeTag: String?): String {
    if (localeTag == null) return id
    val language = Locale.forLanguageTag(localeTag).getDisplayName(Locale.US)
    val tail = id.takeIf { '-' in it }
        ?.split('-')
        ?.lastOrNull { it.isNotEmpty() && it != "local" && it != "network" }
        ?.uppercase(Locale.US)
    return if (tail == null) language else "$language $tail"
}
