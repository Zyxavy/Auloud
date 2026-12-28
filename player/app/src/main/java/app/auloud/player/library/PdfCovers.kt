package app.auloud.player.library

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.renderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val LocalPdfCovers = staticCompositionLocalOf<PdfCovers?> { null }

/** Only visible books request a thumbnail. Never stage an entire non-seekable PDF for the shelf. */
internal class PdfCovers(private val storage: BundleStorage) {
    private val cache = object : LruCache<Pair<String, String>, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Pair<String, String>, value: Bitmap) = value.allocationByteCount
    }
    private val lock = Mutex()

    suspend fun load(id: String, path: String): Bitmap? = withContext(Dispatchers.IO) {
        val key = id to path
        lock.withLock {
            cache.get(key)?.let { return@withLock it }
            try {
                val descriptor = storage.openReadDescriptor(path) ?: return@withLock null
                val document = try {
                    PdfRenderer(descriptor)
                } catch (error: Throwable) {
                    descriptor.close()
                    throw error
                }
                document.use { it.renderPage(0, 480) }.also { cache.put(key, it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                cache.evictAll()
                null
            }
        }
    }
}

@Composable
internal fun pdfCover(book: BookUiModel): Bitmap? {
    val covers = LocalPdfCovers.current ?: return null
    val path = book.pdfCoverSource ?: return null
    if (book.isMissing || book.coverPath != null) return null
    val image = remember(covers, book.id, path) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(covers, book.id, path) {
        image.value = covers.load(book.id, path)
    }
    return image.value
}
