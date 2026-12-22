package app.auloud.player.reader

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Manifest
import app.auloud.player.bundle.PageMark
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.openPdfPages
import app.auloud.player.storage.renderPage
import app.auloud.player.ui.TextButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

data class OriginalPdfSource(val storage: BundleStorage, val path: String)

internal fun originalPdfSource(storage: BundleStorage, bundleDir: String, manifest: Manifest?): OriginalPdfSource? {
    if (manifest?.type != "pdf") return null
    val relative = manifest.source?.file ?: return null
    return BundleValidator.safeJoin(bundleDir, relative)?.let { OriginalPdfSource(storage, it) }
}

internal fun audioPdfPage(chapter: ChapterText?, positionMs: Long, sid: Int?, legacyPages: List<PageMark> = emptyList()): Int? {
    val marks = chapter?.pages.orEmpty().ifEmpty { legacyPages }
    return marks.lastOrNull { it.startMs <= positionMs }?.page
        ?: sid?.let { current -> chapter?.blocks?.firstNotNullOfOrNull { block ->
            block.sentences.firstOrNull { it.sid == current }?.page
        } }
}

internal data class PdfSpeechTarget(val chapterIndex: Int, val sid: Int, val startMs: Long?)

internal suspend fun pdfSpeechTarget(
    page: Int,
    currentIndex: Int,
    current: ChapterText?,
    chapterCount: Int,
    load: suspend (Int) -> ChapterText?
): PdfSpeechTarget? {
    fun find(index: Int, chapter: ChapterText?) = chapter?.blocks?.firstNotNullOfOrNull { block ->
        block.sentences.firstOrNull { it.page == page }?.let { PdfSpeechTarget(index, it.sid, it.startMs) }
    }
    find(currentIndex, current)?.let { return it }
    for (index in 0 until chapterCount) {
        if (index == currentIndex && current != null) continue
        val chapter = load(index) ?: continue
        find(index, chapter)?.let { return it }
        val firstPage = chapter.blocks.firstNotNullOfOrNull { block ->
            block.sentences.firstNotNullOfOrNull { it.page }
        }
        if (firstPage != null && firstPage > page) break
    }
    return null
}

private const val PDF_ZOOM = 1.75f
private data class PdfRequest(val page: Int, val width: Int)
private data class PdfFrame(val page: Int, val count: Int, val bitmap: Bitmap)

@Composable
internal fun OriginalPdfView(
    source: OriginalPdfSource,
    audioPage: Int?,
    onManualPage: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    onFrame: ((Int, Bitmap) -> Unit)? = null,
    initialPage: Int = 1,
    onOpenFailure: (() -> Unit)? = null,
    readPage: (suspend (Int) -> Boolean)? = null
) {
    val context = LocalContext.current.applicationContext
    var requested by remember(source) { mutableIntStateOf(audioPage ?: initialPage) }
    var following by remember(source) { mutableStateOf(true) }
    var zoomed by remember(source) { mutableStateOf(false) }
    var frame by remember(source) { mutableStateOf<PdfFrame?>(null) }
    var failure by remember(source) { mutableStateOf<String?>(null) }
    var attempt by remember(source) { mutableIntStateOf(0) }
    val reportFailure by rememberUpdatedState(onOpenFailure)
    val scope = rememberCoroutineScope()
    var locating by remember(source) { mutableStateOf(false) }
    var unavailablePage by remember(source) { mutableStateOf<Int?>(null) }
    val reportFrame by rememberUpdatedState(onFrame)
    var viewportWidth by remember { mutableIntStateOf(0) }
    val viewport = modifier.fillMaxSize().onSizeChanged { viewportWidth = it.width }
    LaunchedEffect(audioPage, following) {
        if (following && audioPage != null) requested = audioPage
    }
    LaunchedEffect(source, attempt) {
        try {
            withContext(Dispatchers.IO) {
                openPdfPages(context, source.storage, source.path).use { renderer ->
                    val count = renderer.pageCount
                    require(count > 0)
                    fun request() = PdfRequest(
                        requested.coerceIn(1, count),
                        if (zoomed) (viewportWidth * PDF_ZOOM).roundToInt() else viewportWidth
                    )
                    // PdfRenderer is synchronous. Coalesce changes while it runs and discard stale output.
                    snapshotFlow { request() }.collect { target ->
                        if (target.width == 0) return@collect
                        val bitmap = renderer.renderPage(target.page - 1, target.width)
                        var published = false
                        try {
                            withContext(Dispatchers.Main) {
                                if (target == request()) {
                                    failure = null
                                    frame = PdfFrame(target.page, count, bitmap)
                                    published = true
                                    reportFrame?.invoke(target.page, bitmap)
                                }
                            }
                        } finally {
                            if (!published) bitmap.recycle()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = when {
                error is SecurityException -> "This PDF is protected or access was lost."
                frame != null -> "Could not display page $requested."
                else -> "Cannot open this PDF. It may be damaged or unavailable."
            }
        } catch (_: OutOfMemoryError) {
            failure = "Not enough memory to display this page."
        }
        if (failure != null && frame == null) reportFailure?.invoke()
    }
    val current = frame
    when {
        failure != null && current == null -> Box(viewport, contentAlignment = Alignment.Center) {
            Text(failure.orEmpty() + if (onOpenFailure == null) " Switch to Text view to keep reading." else "")
        }
        current == null -> Box(viewport, contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        else -> Column(viewport) {
            val targetPage = requested.coerceIn(1, current.count)
            failure?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message)
                    TextButton(onClick = { failure = null; attempt++ }) { Text("Retry page") }
                    TextButton(onClick = {
                        requested = current.page
                        failure = null
                        attempt++
                    }) { Text("Stay here") }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                TextButton(enabled = !locating && targetPage > 1, onClick = {
                    following = false
                    if (failure != null) attempt++
                    requested = targetPage - 1
                    onManualPage(requested)
                }) { Text("Previous page") }
                if (readPage != null) {
                    TextButton(enabled = !locating && current.page == targetPage, onClick = {
                        locating = true
                        scope.launch {
                            try {
                                if (readPage(current.page)) {
                                    unavailablePage = null
                                    following = true
                                    onManualPage(null)
                                } else {
                                    unavailablePage = current.page
                                }
                            } finally {
                                locating = false
                            }
                        }
                    }) { Text(if (locating) "Finding text..." else "Read from here") }
                }
                TextButton(enabled = !locating && targetPage < current.count, onClick = {
                    following = false
                    if (failure != null) attempt++
                    requested = targetPage + 1
                    onManualPage(requested)
                }) { Text("Next page") }
            }
            if (unavailablePage == current.page) {
                Text("Cannot read this page aloud. Try a page with selectable text.")
            }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                if (onOpenFailure != null) {
                    var number by remember(current.page) { mutableStateOf(current.page.toString()) }
                    OutlinedTextField(
                        value = number,
                        onValueChange = { if (it.length <= 9 && it.all(Char::isDigit)) number = it },
                        modifier = Modifier.width(104.dp),
                        label = { Text("Page") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    val destination = number.toIntOrNull() ?: 0
                    TextButton(enabled = destination in 1..current.count, onClick = {
                        if (failure != null) attempt++
                        requested = destination
                    }) { Text("Go") }
                    Text("of ${current.count}")
                } else Text("Page ${current.page} of ${current.count}")
                TextButton(onClick = { zoomed = !zoomed }) { Text(if (zoomed) "Zoom out" else "Zoom in") }
                if (!following && audioPage != null) {
                    TextButton(onClick = {
                        following = true
                        onManualPage(null)
                    }) { Text("Follow audio") }
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val imageWidth = maxWidth * if (zoomed) PDF_ZOOM else 1f
                key(current.page) {
                    Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).verticalScroll(rememberScrollState())) {
                        val image = remember(current.bitmap) { current.bitmap.asImageBitmap() }
                        Image(
                            bitmap = image,
                            contentDescription = "PDF page ${current.page}",
                            modifier = Modifier.requiredWidth(imageWidth).aspectRatio(image.width.toFloat() / image.height)
                        )
                    }
                }
            }
        }
    }
}
