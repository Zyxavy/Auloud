package app.auloud.player.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.auloud.player.ingest.PickedFile
import app.auloud.player.ingest.checkPdfSize
import app.auloud.player.library.PdfPreview
import app.auloud.player.library.PickDocument
import app.auloud.player.reader.OriginalPdfSource
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class PickedDocument(
    private val context: Context,
    private val previewInUse: () -> Boolean = { false },
    private val beforeFullComparison: suspend () -> Unit = {}
) {
    private val resolver = context.contentResolver
    private val recent = context.getSharedPreferences("recent-pdf", Context.MODE_PRIVATE)
    private val directory = File(context.noBackupFilesDir, "pdf-preview")
    private val files = FileBundleStorage()

    val recentName get() = recent.getString("name", null) ?: recent.getString("pendingName", null)
    val recentUri get() = (recent.getString("uri", null) ?: recent.getString("pendingUri", null))?.let(Uri::parse)

    fun pick(uri: Uri, name: String, resume: Boolean): PickDocument {
        val id = if (resume && recentUri == uri) recent.getString("id", null) else null
        var local = File(directory, "${id ?: UUID.randomUUID()}.pdf")
        var tryDirect = true
        return picked@{ progress, show ->
            val key = uri.toString()
            suspend fun preview(source: OriginalPdfSource, stamp: String?): PdfPreview {
                val sessionId = local.nameWithoutExtension
                val page = if (recent.getString("id", null) == sessionId) recent.getInt("page", 1) else 1
                return PdfPreview(source.copy(viewportId = "preview:$sessionId", title = name), page, local) { shown ->
                    recent.edit().remove("pendingName").remove("pendingUri").putString("uri", key).putString("name", name)
                        .putString("id", sessionId).putInt("page", shown).putString("stamp", stamp).apply()
                }.also { show(it) }
            }
            val mime = runCatching { resolver.getType(uri) }.getOrNull()
            val size = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
                }
            }.getOrNull()
            if (local.isFile) {
                val savedStamp = recent.getString("stamp", null)
                var cached: PdfPreview? = null
                val reuse = matchesOrMissing(uri, local, size) {
                    cached = preview(OriginalPdfSource(files, local.path), savedStamp)
                }
                if (reuse) return@picked local

                cached?.invalidate()
                recent.edit().remove("id").remove("page").remove("stamp").apply()
                local = File(directory, "${UUID.randomUUID()}.pdf")
                tryDirect = true
                currentCoroutineContext().ensureActive()
            }
            clearStale()
            val storage = object : BundleStorage by files {
                override fun openReadDescriptor(path: String) = resolver.openFileDescriptor(uri, "r")
                override fun openInput(path: String) = resolver.openInputStream(uri)
            }
            suspend fun copy(input: InputStream, pdf: Boolean): File {
                if (pdf) {
                    directory.mkdirs()
                    if (size != null && size > directory.usableSpace) throw IOException("Not enough free space for this PDF.")
                }
                val result = PickedFile.copyWithProgress(input, mime, name, size, progress) { suffix ->
                    if (pdf) File(directory, "${local.name}.part")
                    else File.createTempFile("import-", suffix, context.cacheDir)
                }
                if (!pdf) return result
                if (!result.renameTo(local)) {
                    result.delete()
                    throw IOException("Cannot save PDF. Check available space.")
                }
                return local
            }
            val descriptor = try {
                storage.openReadDescriptor(key)
            } catch (_: IOException) {
                null
            }
            val seekable = descriptor != null && runCatching {
                Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
            }.isSuccess
            val stream = descriptor?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
                ?: storage.openInput(key) ?: throw IOException("Select the document again.")
            stream.buffered().use { input ->
                // Until staging completes, compare a bounded sample and metadata on restart.
                val head = ByteArray(if (seekable) 8192 else 4)
                input.mark(head.size)
                var count = 0
                while (count < head.size) {
                    val n = input.read(head, count, head.size - count)
                    if (n <= 0) break
                    count += n
                }
                input.reset()
                val sample = if (count == head.size) head else head.copyOf(count)
                if (PickedFile.suffix(mime, sample, name) != ".pdf") {
                    return@picked copy(input, false)
                }
                val stat = descriptor?.takeIf { seekable }?.let {
                    runCatching { Os.fstat(it.fileDescriptor) }.getOrNull()
                }
                val length = size ?: descriptor?.statSize
                val stamp = "$length:${stat?.st_size}:${stat?.st_mtime}:${sample.contentHashCode()}"
                val savedStamp = recent.getString("stamp", null)
                if (local.nameWithoutExtension == recent.getString("id", null) && stamp != savedStamp) {
                    Log.d("Auloud", "PDF2 interrupted source changed: expected stamp=$savedStamp actual=$stamp")
                    local = File(directory, "${UUID.randomUUID()}.pdf")
                }
                length?.let { checkPdfSize(it) }?.let { throw IOException("PDF $it") }
                runCatching {
                    if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) {
                        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        val owned = recent.getStringSet("ownedGrants", emptySet()).orEmpty()
                        recent.edit().putStringSet("ownedGrants", owned + key).apply()
                    }
                }
                recent.edit().putString("pendingUri", key).putString("pendingName", name).apply()
                if (seekable && tryDirect) {
                    // If a provider refuses a second descriptor, Retry uses the streamed copy.
                    tryDirect = false
                    preview(OriginalPdfSource(storage, key), stamp)
                    copy(input, true)
                    return@picked local
                }
                copy(input, true)
                preview(OriginalPdfSource(files, local.path), stamp)
            }
            local
        }
    }

    private suspend fun matchesOrMissing(
        uri: Uri,
        local: File,
        size: Long?,
        showCached: suspend () -> Unit
    ): Boolean {
        val source = try {
            resolver.openInputStream(uri) ?: throw IOException("Select the document again.")
        } catch (_: FileNotFoundException) {
            showCached()
            return true
        }
        source.use { input ->
            var remaining = local.length()
            if (size != null && size >= 0 && size != remaining) return false
            local.inputStream().use { cached ->
                val expected = ByteArray(32 * 1024)
                val actual = ByteArray(expected.size)
                suspend fun compareChunk(limit: Int): Boolean {
                    currentCoroutineContext().ensureActive()
                    val count = cached.read(expected, 0, limit)
                    if (count < 0) return false
                    remaining -= count
                    var offset = 0
                    while (offset < count) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(actual, offset, count - offset)
                        if (read <= 0) return false
                        offset += read
                    }
                    return expected.contentEquals(actual)
                }
                if (!compareChunk(8192)) return false
                showCached()
                currentCoroutineContext().ensureActive()
                beforeFullComparison()
                while (remaining > 0) {
                    if (!compareChunk(expected.size)) return false
                }
                currentCoroutineContext().ensureActive()
                return input.read() == -1
            }
        }
    }

    fun clearStale() {
        // A new picker result can arrive while the service still needs an earlier copy or grant.
        if (previewInUse()) return
        val owned = recent.getStringSet("ownedGrants", emptySet()).orEmpty()
        val retained = owned.filterTo(mutableSetOf()) { key ->
            key == recentUri?.toString() || runCatching {
                resolver.releasePersistableUriPermission(Uri.parse(key), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isFailure
        }
        if (retained != owned) recent.edit().putStringSet("ownedGrants", retained).apply()
        val keep = recent.getString("id", null)
        directory.listFiles()?.filter { it.name != "$keep.pdf" }?.forEach { it.delete() }
    }
}
