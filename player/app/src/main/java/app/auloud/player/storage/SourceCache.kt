package app.auloud.player.storage

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Copies a source document to a private, size-bounded file owned by the caller. */
internal suspend fun cacheSourceFile(
    context: Context,
    descriptor: ParcelFileDescriptor,
    suffix: String,
    maxBytes: Long
): File = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
    val temp = File.createTempFile("reader-source-", suffix, context.cacheDir)
    var complete = false
    try {
        temp.outputStream().use { output ->
            val buffer = ByteArray(8192)
            var copied = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                copied += read
                if (copied > maxBytes) throw IOException("Document exceeds the temporary copy limit")
                output.write(buffer, 0, read)
            }
        }
        complete = true
        temp
    } finally {
        if (!complete) temp.delete()
    }
}
