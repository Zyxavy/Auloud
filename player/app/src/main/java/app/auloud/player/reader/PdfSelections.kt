package app.auloud.player.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Composable
internal fun rememberPdfSelections(source: OriginalPdfSource): PdfSelections {
    val context = LocalContext.current.applicationContext
    val selections = remember(context, source.storage, source.path, source.viewportId) {
        PdfSelections { AndroidPdfPageSearchBackend(context).open(source) }
    }
    LaunchedEffect(selections) {
        try {
            awaitCancellation()
        } finally {
            selections.close()
        }
    }
    return selections
}

/** Fill the two geometry slots with visible pages first, then the next turn. */
internal fun pdfWarmPages(visible: Set<Int>, count: Int): List<Int> {
    val pages = visible.take(2)
    val page = pages.singleOrNull() ?: return pages
    return when {
        page < count -> listOf(page, page + 1)
        page > 1 -> listOf(page, page - 1)
        else -> pages
    }
}

// PDDocument.load is synchronous. During rapid reader replacement a cancelled
// open may still be parsing. Never let those allocations pile up across viewers.
private val openingSelectionDocument = Mutex()

/** One private PDFBox document per viewer. Serialize access, including disposal. */
internal class PdfSelections(private val open: suspend () -> PdfPageSearchDocument) {
    private class Preempted : Exception()
    private val mutex = Mutex()
    private val cache = PdfSelectionCache(maxEntries = 2)
    private val waiting = mutableListOf<Int>()
    private var document: PdfPageSearchDocument? = null
    private var closed = false

    fun cached(page: Int): PdfSelection? = synchronized(cache) { cache.get(page) }

    suspend fun page(page: Int): PdfSelection {
        synchronized(cache) {
            cache.get(page)?.let { return it }
            waiting.add(page)
        }
        try {
            return extract(page, speculative = false)
        } finally {
            synchronized(cache) { waiting.remove(page) }
        }
    }

    private suspend fun extract(page: Int, speculative: Boolean): PdfSelection = withContext(Dispatchers.IO) {
        fun checkpoint() {
            ensureActive()
            if (speculative && synchronized(cache) { waiting.isNotEmpty() && page !in waiting }) {
                throw Preempted()
            }
        }
        mutex.withLock {
            if (closed) throw CancellationException("PDF viewer closed")
            require(page >= 1)
            cached(page)?.let { return@withLock it }
            checkpoint()
            val pdf = document ?: openingSelectionDocument.withLock {
                checkpoint()
                open().also { document = it }
            }
            checkpoint()
            val glyphs = pdf.extractPageGlyphs(page, ::checkpoint)
            checkpoint()
            val selection = PdfSelection(glyphs)
            ensureActive()
            synchronized(cache) { cache.put(page, selection) }
            selection
        }
    }

    suspend fun warm(page: Int, pressed: Boolean = false) {
        try {
            if (pressed) this.page(page) else extract(page, speculative = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Retry on explicit selection so the toolbar can show the actual error.
        } catch (_: OutOfMemoryError) {
            // Optional prefetch must not take down the reader.
        }
    }

    suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        mutex.withLock {
            closed = true
            synchronized(cache) { cache.clear() }
            document?.close()
            document = null
        }
    }
}
