package app.auloud.player.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.auloud.player.ingest.MAX_PDF_BYTES
import java.io.IOException
import kotlin.math.roundToInt

internal suspend fun openPdfPages(context: Context, storage: BundleStorage, path: String): PdfRenderer {
    val original = storage.openReadDescriptor(path) ?: throw IOException("PDF source unavailable")
    val seekable = try {
        Os.lseek(original.fileDescriptor, 0L, OsConstants.SEEK_SET)
        true
    } catch (_: ErrnoException) {
        false
    }
    val descriptor = if (seekable) original else copyPdfToSeekableFile(context, original)
    try {
        return PdfRenderer(descriptor)
    } catch (error: Exception) {
        descriptor.close()
        throw error
    } catch (error: OutOfMemoryError) {
        descriptor.close()
        throw error
    }
}

private suspend fun copyPdfToSeekableFile(context: Context, original: ParcelFileDescriptor): ParcelFileDescriptor {
    val temp = cacheSourceFile(context, original, ".pdf", MAX_PDF_BYTES)
    try {
        return ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
    } finally {
        // The opened descriptor remains usable after Android unlinks its temporary file.
        temp.delete()
    }
}

internal fun PdfRenderer.renderPage(index: Int): Bitmap = openPage(index).use { page ->
    val scale = 1200f / maxOf(page.width, page.height)
    val width = (page.width * scale).roundToInt().coerceAtLeast(1)
    val height = (page.height * scale).roundToInt().coerceAtLeast(1)
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.WHITE)
        page.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
    }
}
