package app.auloud.player.reader

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import app.auloud.player.bundle.ChapterText
import app.auloud.player.settings.PrefsReaderModeStore
import kotlin.math.roundToInt

@Composable
internal fun rememberPagePosition(
    listState: LazyListState,
    state: ReaderState,
    chapter: ChapterText,
    locations: Map<Int, SentenceIndex.SentenceLocation>,
    pageBookId: String?,
    paged: Boolean,
    fontSize: ReaderFontSize,
    lineSpacing: ReaderLineSpacing,
    speakerNames: Boolean,
    paragraphBottomPadding: Int,
    paragraphAt: (Int) -> ComposedParagraph?
): Boolean {
    val context = LocalContext.current.applicationContext
    val pagePrefs = remember(context, pageBookId) { pageBookId?.let { PrefsReaderModeStore.fromContext(context) } }
    var pageAnchor by remember(chapter, pageBookId) {
        mutableStateOf(
            if (paged && !state.isPlaying) {
                val saved = pageBookId?.let { pagePrefs?.readPageAnchor(it) }
                saved?.takeIf { it.chapterIndex == state.chapterIndex && locations.containsKey(it.sid) }
                    ?: state.currentSid?.let { ReaderPageAnchor(state.chapterIndex, it, 0) }
            } else null
        )
    }
    var restoringPage by remember(chapter) { mutableStateOf(pageAnchor != null) }
    val configuration = LocalConfiguration.current
    LaunchedEffect(chapter, fontSize, lineSpacing, speakerNames, configuration) {
        val anchor = pageAnchor
        val location = anchor?.sid?.let(locations::get)
        restoringPage = paged && !state.isPlaying && location != null
        if (!restoringPage || anchor == null || location == null) return@LaunchedEffect
        try {
            scrollToReaderAnchor(listState, location, anchor.offsetInSentence, paragraphBottomPadding, paragraphAt)
        } finally {
            restoringPage = false
        }
    }
    if (paged && !restoringPage) {
        LaunchedEffect(listState, chapter, pageBookId) {
            snapshotFlow {
                if (listState.isScrollInProgress) null else listState.layoutInfo.visibleItemsInfo.firstOrNull()
            }.collect { item ->
                if (item == null) return@collect
                val paragraph = paragraphAt(item.index)
                val text = paragraph?.textLayout
                val charOffset = if (text != null) {
                    val y = -item.offset - paragraphTextInset(item, text, paragraphBottomPadding)
                    text.getLineStart(text.getLineForVerticalPosition(y.coerceAtLeast(0).toFloat()))
                } else 0
                val range = paragraph?.layout?.sentences?.firstOrNull { charOffset in it.start until it.end }
                val sid = range?.sid ?: chapter.blocks.getOrNull(item.index)?.sentences?.firstOrNull()?.sid
                    ?: return@collect
                val anchor = ReaderPageAnchor(state.chapterIndex, sid, charOffset - (range?.start ?: charOffset))
                if (anchor != pageAnchor) {
                    pageAnchor = anchor
                    if (pageBookId != null) pagePrefs?.savePageAnchor(pageBookId, anchor)
                }
            }
        }
    }
    return restoringPage
}

internal suspend fun scrollToReaderAnchor(
    listState: LazyListState,
    location: SentenceIndex.SentenceLocation,
    offsetInSentence: Int,
    paragraphBottomPadding: Int,
    paragraphAt: (Int) -> ComposedParagraph?
) {
    val index = location.blockIndex
    listState.scrollToItem(index)
    withFrameNanos { }
    val paragraph = paragraphAt(index) ?: return
    val range = paragraph.layout.sentences.getOrNull(location.indexInBlock) ?: return
    val text = paragraph.textLayout ?: return
    val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val offset = range.start + offsetInSentence.coerceIn(0, (range.end - range.start - 1).coerceAtLeast(0))
    val top = text.getLineTop(text.getLineForOffset(offset)).roundToInt()
    listState.scrollToItem(index, paragraphTextInset(item, text, paragraphBottomPadding) + top)
}

internal fun readerPageBottom(
    state: LazyListState,
    paragraphPaddingPx: Int,
    paragraphLayout: (LazyListItemInfo) -> TextLayoutResult?
): Int {
    val info = state.layoutInfo
    val bottom = info.viewportEndOffset
    val last = info.visibleItemsInfo.lastOrNull() ?: return bottom
    if (!state.canScrollForward || last.offset + last.size <= bottom) return bottom
    val text = paragraphLayout(last) ?: return bottom
    val textTop = last.offset + paragraphTextInset(last, text, paragraphPaddingPx)
    val line = text.getLineForVerticalPosition((bottom - textTop).toFloat())
    return completeLinePageBottom(
        bottom,
        textTop + text.getLineTop(line).roundToInt(),
        textTop + text.getLineBottom(line).roundToInt()
    )
}

internal fun paragraphTextInset(item: LazyListItemInfo, text: TextLayoutResult, paddingPx: Int): Int =
    (item.size - text.size.height - paddingPx).coerceAtLeast(0)
