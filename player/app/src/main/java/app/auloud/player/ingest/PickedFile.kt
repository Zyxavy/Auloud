package app.auloud.player.ingest

import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Scratch copy of a picked document. The scratch suffix routes PDF vs EPUB
 * in the import runner, so it comes from the content (a %PDF header), then
 * the MIME type, and only last from the display name.
 */
object PickedFile {

    private val pdfMagic = "%PDF".toByteArray(Charsets.US_ASCII)
    private val zipMagic = byteArrayOf(0x50, 0x4B, 3, 4)

    private fun startsWith(head: ByteArray, magic: ByteArray) =
        head.size >= magic.size && magic.indices.all { head[it] == magic[it] }

    fun suffix(mimeType: String?, head: ByteArray, displayName: String): String {
        if (startsWith(head, pdfMagic)) return ".pdf"
        if (startsWith(head, zipMagic)) return ".epub"
        return when {
            mimeType.equals("application/pdf", ignoreCase = true) -> ".pdf"
            mimeType.equals("application/epub+zip", ignoreCase = true) -> ".epub"
            displayName.endsWith(".pdf", ignoreCase = true) -> ".pdf"
            else -> ".epub"
        }
    }

    /**
     * Streams [input] into the file [newTarget] names for the detected suffix.
     * PDFs over the size cap are refused from the declared size up front and
     * while copying. Cancellation propagates; any failure deletes the partial file.
     */
    suspend fun copy(
        input: InputStream,
        mimeType: String?,
        displayName: String,
        declaredSize: Long?,
        newTarget: (suffix: String) -> File
    ): File = copyWithProgress(input, mimeType, displayName, declaredSize, {}, newTarget)

    internal suspend fun copyWithProgress(
        input: InputStream,
        mimeType: String?,
        displayName: String,
        declaredSize: Long?,
        onBytes: (Long) -> Unit,
        newTarget: (String) -> File
    ): File {
        val buf = ByteArray(8192)
        // A stream may return fewer than 4 bytes per read; fill the sniff header first.
        var read = 0
        while (read < zipMagic.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n <= 0) break
            read += n
        }
        if (read <= 0) throw IOException("$displayName: picked document is empty")
        val suffix = suffix(mimeType, buf.copyOf(read), displayName)
        val isPdf = suffix == ".pdf"
        if (isPdf && declaredSize != null) {
            checkPdfSize(declaredSize)?.let { throw IOException("$displayName: PDF $it") }
        }
        val target = newTarget(suffix)
        try {
            target.outputStream().use { output ->
                var total = 0L
                while (read > 0) {
                    currentCoroutineContext().ensureActive()
                    total += read
                    if (isPdf) checkPdfSize(total)?.let { throw IOException("$displayName: PDF $it") }
                    output.write(buf, 0, read)
                    onBytes(total)
                    currentCoroutineContext().ensureActive()
                    read = input.read(buf)
                    currentCoroutineContext().ensureActive()
                }
            }
        } catch (e: Exception) {
            try {
                target.delete()
            } catch (_: Exception) {
            }
            if (e is CancellationException || e is IOException) throw e
            throw IOException("$displayName: cannot read picked file (${e.message})", e)
        }
        return target
    }

    /**
     * Deletes leftover scratch copies (`import-*` in [cacheDir]) from a killed
     * process. Skipped while an import is active: a rotation recreates the
     * activity but keeps the running import, whose scratch file must survive.
     */
    fun clearStale(cacheDir: File, importActive: Boolean) {
        if (importActive) return
        cacheDir.listFiles { f -> f.name.startsWith("import-") }?.forEach { it.delete() }
    }
}
