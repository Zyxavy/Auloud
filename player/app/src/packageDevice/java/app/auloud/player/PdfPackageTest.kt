package app.auloud.player

import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.ingest.PdfStructure
import app.auloud.player.ingest.openPdfBook
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.storage.openPdfPages
import app.auloud.player.storage.renderPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Test

class PdfPackageTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    private fun fixture(name: String, test: (File) -> Unit) {
        val file = File.createTempFile("harbor", ".pdf", context.cacheDir)
        try {
            runner.context.assets.open("p9/$name.pdf").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            test(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun plainAndOwnerEncryptedText() {
        for (name in listOf("plain", "owner")) fixture(name) { file ->
            openPdfBook(file, context).use { book ->
                check(book.title == "P9 Harbor $name" && book.author == "Auloud")
                check(book.pageCount == 2)
                val pages = book.pagesText(1, 2)
                check("Harbor page 1" in pages.first() && "Harbor page 2" in pages.last())
                check(runBlocking { PdfStructure.chapters(book) }.single().blocks.isNotEmpty())
            }
        }
    }

    @Test
    fun passwordRequired() = fixture("locked") { file ->
        assertThrows(InvalidPasswordException::class.java) {
            openPdfBook(file, context).close()
        }
    }

    @Test
    fun originalPagePixels() = fixture("plain") { file ->
        runBlocking {
            openPdfPages(context, FileBundleStorage(), file.path).use { renderer ->
                check(renderer.pageCount == 2)
                val bitmap = renderer.renderPage(1, 400)
                try {
                    check(bitmap.getPixel(200, 260) == Color.BLACK)
                    check(bitmap.getPixel(10, 10) == Color.WHITE)
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }
}
