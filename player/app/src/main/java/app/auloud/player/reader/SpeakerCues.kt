package app.auloud.player.reader

import app.auloud.player.bundle.Block

/**
 * RD6e: speaker cue text for multi-voice books. Only real speaker names (1.x books
 * rendered with a cast) give a cue; the 2.0 keys `narrator` and `dialogue` do not.
 */
fun cueName(speaker: String): String? =
    if (speaker == "narrator" || isDialogueSpeaker(speaker)) null else speaker.uppercase()

/** The cue of the first sentence in [block] that has one, else null. */
fun blockCue(block: Block): String? = block.sentences.firstNotNullOfOrNull { cueName(it.speaker) }

fun chapterHasCues(blocks: List<Block>): Boolean = blocks.any { blockCue(it) != null }
