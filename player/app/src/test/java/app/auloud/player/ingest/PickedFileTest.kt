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
    fun suffix_zipHeadBeatsAPdfMime() {
        assertEquals(".epub", PickedFile.suffix("application/pdf", zipHead, "x.pdf"))
    }

    @Test
    fun copy_fillsTheSniffHeaderAcrossShortReads() = runBlocking {
        val trickle = object : InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < pdfHead.size) pdfHead[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= pdfHead.size) return -1
                b[off] = pdfHead[pos++]
                return 1
            }
        }
        val out = PickedFile.copy(trickle, null, "book", null, ::target)
        assertTrue(out.name.endsWith(".pdf"))
        assertEquals(pdfHead.toList(), out.readBytes().toList())
    }

    @Test
    fun copy_oversizeMessageIsClearAndNamesTheFileOnce() {
        val err = runCatching {
            runBlocking {
                PickedFile.copy(ByteArrayInputStream(pdfHead), null, "big.pdf", MAX_PDF_BYTES + 1, ::target)
            }
        }.exceptionOrNull()
        assertEquals("big.pdf: PDF too large (max 100 MB)", err?.message)
    }

    @Test
    fun clearStale_deletesScratchOnlyWhenNoImportIsActive() {
        val scratch = File(temp.root, "import-1.epub").apply { writeText("x") }
        val other = File(temp.root, "keep.txt").apply { writeText("x") }
        PickedFile.clearStale(temp.root, importActive = true)
        assertTrue("a rotation must not delete the running import's file", scratch.exists())
        PickedFile.clearStale(temp.root, importActive = false)
        assertFalse(scratch.exists())
        assertTrue(other.exists())
    }

    @Test
    fun suffix_mimeThenNameThenEpub() {
        val blank = byteArrayOf(1, 2, 3, 4)
        assertEquals(".pdf", PickedFile.suffix("application/pdf", blank, "x"))
        assertEquals(".epub", PickedFile.suffix("application/epub+zip", blank, "x.pdf"))
        assertEquals(".pdf", PickedFile.suffix(null, blank, "x.PDF"))
        assertEquals(".epub", PickedFile.suffix(null, blank, "book"))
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
