package app.auloud.player.reader

import app.auloud.player.bundle.ChapterText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun readerNavigationTarget(
    explicit: ReaderPageAnchor?,
    restored: ReaderPageAnchor?,
    chapterIndex: Int,
    locations: Map<Int, SentenceIndex.SentenceLocation>
): ReaderPageAnchor? = sequenceOf(explicit, restored).filterNotNull().firstOrNull {
    it.chapterIndex == chapterIndex && locations.containsKey(it.sid)
}

/** A sid is meaningful only in the loaded chapter that reported it. */
internal class ReadingPositionDebounce(
    private val scope: CoroutineScope,
    private val delayMs: Long,
    private val chapter: () -> ChapterText?,
    private val settle: (Int) -> Unit
) {
    private var pending: Job? = null

    fun report(sid: Int) {
        cancel()
        val source = chapter() ?: return
        pending = scope.launch {
            delay(delayMs)
            if (chapter() === source) settle(sid)
        }
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }
}
