package app.auloud.player.storage

import android.content.Context
import app.auloud.player.ingest.EpubContainerReader
import app.auloud.player.ingest.EpubSpineDocument
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile

internal suspend fun openEpubLayout(context: Context, storage: BundleStorage, path: String): EpubLayoutArchive {
    val descriptor = storage.openReadDescriptor(path) ?: throw IOException("EPUB source unavailable")
    val source = cacheSourceFile(context, descriptor, ".epub", EpubContainerReader.MAX_TOTAL_BYTES)
    try {
        val spine = EpubContainerReader.read(source).getOrThrow().spine.filter { it.isLinear && !it.isNav }
        if (spine.isEmpty()) throw IOException("EPUB has no readable sections")
        return EpubLayoutArchive(ZipFile(source), spine)
    } finally {
        source.delete()
    }
}

internal class EpubLayoutArchive(private val zip: ZipFile, val spine: List<EpubSpineDocument>) : Closeable {
    fun section(index: Int): String {
        val path = spine[index].href
        val entry = zip.getEntry(path) ?: throw IOException("EPUB section missing")
        return EpubContainerReader.readEntryCapped(zip, entry, MAX_SECTION_BYTES).toString(Charsets.UTF_8)
    }

    fun asset(path: String): InputStream? {
        val entry = zip.getEntry(path) ?: return null
        if (entry.isDirectory || entry.size !in 0..MAX_ASSET_BYTES) return null
        return object : FilterInputStream(zip.getInputStream(entry)) {
            private var remaining = MAX_ASSET_BYTES

            override fun read(): Int {
                if (remaining == 0L) return -1
                val value = super.read()
                if (value >= 0) remaining--
                return value
            }

            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                if (remaining == 0L) return -1
                val read = super.read(bytes, offset, minOf(count.toLong(), remaining).toInt())
                if (read > 0) remaining -= read
                return read
            }

            override fun skip(count: Long): Long {
                val skipped = super.skip(minOf(count, remaining))
                remaining -= skipped
                return skipped
            }
        }
    }

    override fun close() = zip.close()

    private companion object {
        const val MAX_SECTION_BYTES = 4L * 1024 * 1024
        const val MAX_ASSET_BYTES = 12L * 1024 * 1024
    }
}
