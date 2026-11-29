package app.auloud.player.ingest

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PickedFileTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val pdfHead = "%PDF-1.7 rest".toByteArray()
    private val zipHead = byteArrayOf(0x50, 0x4B, 3, 4)

    private fun target(suffix: String) = File(temp.root, "import-1$suffix")

    @Test
    fun suffix_headBeatsAWrongName() {
        assertEquals(".pdf", PickedFile.suffix(null, pdfHead, "book.epub"))
        assertEquals(".pdf", PickedFile.suffix(null, pdfHead, "book.epub".uppercase()))
    }

    @Test
    fun suffix_mimeThenNameThenEpub() {
        assertEquals(".pdf", PickedFile.suffix("application/pdf", zipHead, "x"))
        assertEquals(".epub", PickedFile.suffix("application/epub+zip", zipHead, "x.pdf"))
        assertEquals(".pdf", PickedFile.suffix(null, zipHead, "x.PDF"))
        assertEquals(".epub", PickedFile.suffix(null, zipHead, "book"))
    }

    @Test
    fun copy_keepsPdfSuffixForPdfBytesNamedEpub() = runBlocking {
        val out = PickedFile.copy(ByteArrayInputStream(pdfHead), null, "book.epub", null, ::target)
        assertTrue(out.name.endsWith(".pdf"))
        assertEquals(pdfHead.toList(), out.readBytes().toList())
    }

    @Test
    fun copy_refusesDeclaredOversizePdfBeforeWriting() {
        val err = runCatching {
            runBlocking {
                PickedFile.copy(ByteArrayInputStream(pdfHead), null, "big.pdf", MAX_PDF_BYTES + 1, ::target)
            }
        }.exceptionOrNull()
        assertTrue(err is IOException)
        assertFalse(target(".pdf").exists())
    }

    @Test
    fun copy_stopsPastTheCapWhenSizeUnknownAndDeletesPartial() {
        val endless = object : InputStream() {
            var first = true
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (first) {
                    first = false
                    pdfHead.copyInto(b)
                    return pdfHead.size
                }
                return len
            }
        }
        val err = runCatching {
            runBlocking { PickedFile.copy(endless, null, "big.pdf", null, ::target) }
        }.exceptionOrNull()
        assertTrue("got $err", err is IOException)
        assertFalse(target(".pdf").exists())
    }

    @Test
    fun copy_cancellationIsNotWrappedAndDeletesPartial() {
        val cancelling = object : InputStream() {
            var n = 0
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (n++ == 0) { zipHead.copyInto(b); return zipHead.size }
                throw CancellationException("cancel")
            }
        }
        val err = runCatching {
            runBlocking { PickedFile.copy(cancelling, null, "a.epub", null, ::target) }
        }.exceptionOrNull()
        assertTrue("got $err", err is CancellationException)
        assertFalse(target(".epub").exists())
    }
}
