package app.auloud.player.reader

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntSize
import app.auloud.player.storage.PdfSheet
import app.auloud.player.storage.openPdfPages
import app.auloud.player.storage.renderSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

internal class PdfPages(initial: PdfViewport) {
    var view by mutableStateOf(initial)
    var pane by mutableStateOf(IntSize.Zero)
    var count by mutableIntStateOf(0)
    var navigation by mutableIntStateOf(0)
    var error by mutableStateOf<String?>(null)
    var retry by mutableIntStateOf(0)
    var lastGood by mutableStateOf<Pair<PdfViewport, PdfSheet>?>(null)
    val drawn = Channel<Pair<PdfViewport, PdfSheet>>(Channel.CONFLATED)
    private val aspects = mutableStateMapOf<Int, Float>()
    private val cache = PdfCache<PdfSheet>(pdfCacheBudget(Runtime.getRuntime().maxMemory())) {
        it.bitmap.allocationByteCount
    }
    private var revision by mutableIntStateOf(0)
    val cacheBytes: Long get() = cache.bytes

    fun height(page: Int) = (pane.width * view.zoom * (aspects[page] ?: 1.3f)).coerceAtLeast(16f)
    fun requests() = view.requests(pane.width, pane.height, count, ::height)
    fun details(frames: Map<Int, PdfFrame> = visibleFrames()) = frames.flatMap { (page, frame) ->
        frame.tiles(page, pane).map { PdfRequest(page, it.region.width, it) }
    }
    fun sheet(key: PdfRequest): PdfSheet? {
        // Cache access and publication are confined to the UI thread.
        revision
        return cache[key]
    }

    suspend fun render(context: Context, source: OriginalPdfSource) = withContext(Dispatchers.IO) {
        openPdfPages(context, source.storage, source.path).use { renderer ->
            val total = renderer.pageCount
            require(total > 0)
            withContext(Dispatchers.Main) {
                view = view.copy(page = view.page.coerceIn(1, total))
                count = total
            }
            // Only this collector opens pages. A synchronous native render can finish
            // after a fling, so check the live viewport again before transferring ownership.
            snapshotFlow { Triple(retry, requests(), view to pane) }.collectLatest { (attempt, wanted, _) ->
                // Keep previews available during gestures. Refine the visible parts only
                // after learning the actual page dimensions from those previews.
                suspend fun renderBatch(batch: List<PdfRequest>) {
                    for (key in batch) {
                        fun active() = if (key.tile == null) requests() else requests() + details()
                        val needed = withContext(Dispatchers.Main) {
                            attempt == retry && key in active() && cache[key] == null
                        }
                        if (!needed) continue
                        val result = try {
                            renderer.renderSheet(key.page - 1, key.width, key.tile?.region)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            failure(key, attempt, "Could not display page ${key.page}.")
                            break
                        } catch (_: OutOfMemoryError) {
                            failure(key, attempt, "Not enough memory to display this page.")
                            break
                        }
                        var accepted = false
                        try {
                            withContext(Dispatchers.Main) {
                                val current = active()
                                if (attempt == retry && key in current) {
                                    accepted = cache.publish(key, result, current)
                                    if (accepted) {
                                        aspects[key.page] = result.aspect
                                        revision++
                                    }
                                }
                            }
                        } finally {
                            if (!accepted) result.bitmap.recycle()
                        }
                        if (!accepted) break
                    }
                }
                renderBatch(wanted)
                // Avoid allocating a fresh screen of detail bitmaps for every drag event.
                delay(70)
                renderBatch(withContext(Dispatchers.Main) { details() })
            }
        }
    }

    private suspend fun failure(key: PdfRequest, attempt: Int, message: String) {
        withContext(Dispatchers.Main) {
            if (attempt == retry && requests().firstOrNull() == key) {
                error = message
            }
        }
    }
}
