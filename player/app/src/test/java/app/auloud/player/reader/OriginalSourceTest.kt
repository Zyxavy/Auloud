package app.auloud.player.reader

import app.auloud.player.bundle.Manifest
import app.auloud.player.bundle.SourceInfo
import app.auloud.player.storage.FileBundleStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OriginalSourceTest {
    @Test
    fun omissionReplacesOriginalViewWithVerificationNotice() {
        val storage = FileBundleStorage()
        val hash = "a".repeat(64)
        for (type in listOf("epub", "pdf")) {
            val omitted = Manifest(
                specVersion = "1.3", id = "book", title = "Book", type = type,
                chapters = emptyList(), source = SourceInfo(sha256 = hash, omitted = true)
            )
            assertNull(originalEpubSource(storage, "book", omitted))
            assertNull(originalPdfSource(storage, "book", omitted))
            assertEquals(
                "Original ${type.uppercase()} unavailable. The source file was omitted and cannot be verified.",
                originalOmissionNotice(omitted)
            )

            val included = omitted.copy(source = SourceInfo("source/book.$type", hash))
            assertNull(originalOmissionNotice(included))
            val path = if (type == "epub") originalEpubSource(storage, "book", included)?.path
                else originalPdfSource(storage, "book", included)?.path
            assertEquals("book/source/book.$type", path)
            assertNull(originalOmissionNotice(included.copy(specVersion = "1.1", source = null)))
        }
    }
}
