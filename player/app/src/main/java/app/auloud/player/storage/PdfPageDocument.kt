package app.auloud.player.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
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

internal fun pdfRenderSize(width: Int, height: Int, targetWidth: Int): Pair<Int, Int> {
    require(width > 0 && height > 0 && targetWidth > 0)
    val scale = minOf(targetWidth.toDouble() / width, 1200.0 / maxOf(width, height))
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

internal fun PdfRenderer.renderPage(index: Int, targetWidth: Int): Bitmap =
    renderSheet(index, targetWidth).bitmap

internal data class PdfSheet(val bitmap: Bitmap, val aspect: Float)

internal data class PdfRegion(
    val width: Int, val height: Int, val pageWidth: Float, val pageHeight: Float,
    val left: Float, val top: Float
)

internal fun PdfRenderer.renderSheet(index: Int, targetWidth: Int, region: PdfRegion? = null): PdfSheet = openPage(index).use { page ->
    val (width, height) = if (region == null) pdfRenderSize(page.width, page.height, targetWidth)
        else region.width to region.height
    val transform = region?.let {
        Matrix().apply {
            setScale(it.pageWidth / page.width, it.pageHeight / page.height)
            postTranslate(-it.left, -it.top)
        }
    }
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        PdfSheet(bitmap, page.height.toFloat() / page.width)
    } catch (error: Throwable) {
        bitmap.recycle()
        throw error
    }
}
