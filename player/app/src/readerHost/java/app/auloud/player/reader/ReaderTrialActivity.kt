package app.auloud.player.reader

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import app.auloud.player.bundle.Block
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.Sentence
import app.auloud.player.data.ReaderMark
import app.auloud.player.library.DocumentImportScreen
import app.auloud.player.library.DocumentDetails
import app.auloud.player.library.LocalPdfCovers
import app.auloud.player.library.PdfCovers
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import app.auloud.player.library.BookUiModel
import app.auloud.player.library.LibraryScreen
import app.auloud.player.library.LibraryFilter
import app.auloud.player.library.PrefsLibraryFavoritesStore
import app.auloud.player.library.LibraryUiState
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.PdfPreview
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.tts.StreamTextRange
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.ThemeMode
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.delay

class ReaderTrialActivity : ComponentActivity() {
    private val chapter = ChapterText("2.0", 1, "Harbor", blocks = (1..160).map { id ->
        val line = "Boats moved along the harbor wall. The ferry carried passengers past the lighthouse on trip $id."
        Block(id, "para", sentences = listOf(Sentence(id, "narrator", text = line)))
    })
    private val marks = (1..160).map {
        ReaderMark(it.toLong(), "harbor", 0, it, 38, it, 61, true, "ferry", "")
    }
    private enum class Phase { Ready, Reading, Pdf, Manual }
    private var phase by mutableStateOf(Phase.Ready)
    private var word by mutableIntStateOf(0)
    private var page by mutableIntStateOf(1)
    @Volatile var readingDone = false
        private set
    @Volatile var pdfDone = false
        private set
    @Volatile var lastPage = 0
        private set
    @Volatile var pixelWidth = 0
        private set
    @Volatile var pixelHeight = 0
        private set
    @Volatile var frameCount = 0
        private set
    @Volatile var renderedBytes = 0L
        private set
    @Volatile var cacheBytes = 0L
        private set
    @Volatile var fidelity = true
        private set
    @Volatile var libraryAction: String? = null
        private set
    private val favorites by lazy { PrefsLibraryFavoritesStore.fromContext(this) }
    private var filter by mutableStateOf(LibraryFilter.All)
    private var favoriteIds by mutableStateOf(emptySet<String>())

    fun showWord(index: Int) { word = index }
    private val epubLines = listOf(
        "The lighthouse keeper opened the gate.",
        "A small boat slipped away from the pier.",
        "The next signal came from the island."
    )

    private fun trialEpub(): OriginalEpubSource {
        val file = File(cacheDir, "reader-trial.epub")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry("mimetype", "application/epub+zip")
            entry("META-INF/container.xml", """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                <rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
            entry("book.opf", """<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Harbor</dc:title></metadata>
                <manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
                <item id="b" href="b.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
            entry("a.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body>
                <p>${epubLines[0]}</p><p style="margin-top:80px">${epubLines[1]}</p></body></html>""")
            entry("b.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body>
                <p style="margin-top:160px">${epubLines[2]}</p></body></html>""")
        }
        return OriginalEpubSource(FileBundleStorage(), file.absolutePath)
    }
    fun startReading() { phase = Phase.Reading }
    fun startPdf() { phase = Phase.Pdf }
    fun manualPage(number: Int) {
        phase = Phase.Manual
        page = number
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("libraryTrial", false)) favoriteIds = favorites.favoriteIds()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (intent.getBooleanExtra("epubTrial", false)) {
            val epub = trialEpub()
            val text = ChapterText("2.0", 1, "Harbor", blocks = epubLines.mapIndexed { i, line ->
                Block(i + 1, "para", sentences = listOf(Sentence(i + 1, "narrator", text = line)))
            })
            setContent {
                AuloudTheme(ThemeMode.Light) {
                    OriginalEpubView(epub, text, currentSid = word.takeIf { it > 0 })
                }
            }
            return
        }
        val pdf = File(cacheDir, "reader-trial.pdf")
        createPdf(pdf, if (intent.getBooleanExtra("mixedPages", false)) 1000 else 24)
        val source = OriginalPdfSource(FileBundleStorage(), pdf.absolutePath, intent.getStringExtra("markSession"), title = "Harbor")
        val preview = if (intent.getBooleanExtra("speechPreview", false)) {
            val id = "preview:" + requireNotNull(intent.getStringExtra("previewSession"))
            PdfPreview(source.copy(viewportId = id), 24, pdf) { lastPage = it }
        } else null
        setContent {
            AuloudTheme(if (intent.getBooleanExtra("darkShelf", false)) ThemeMode.Dark else ThemeMode.Light) {
                Box(Modifier.fillMaxSize()) {
                    if (intent.getBooleanExtra("libraryTrial", false)) {
                        val book = BookUiModel(
                            id = "harbor", title = "Harbor", author = null, coverPath = null,
                            durationMs = 0, progressFraction = null, isMissing = false,
                            pdfCoverSource = pdf.absolutePath, bundleDir = cacheDir.absolutePath, renderState = "none", isFavorite = "harbor" in favoriteIds
                        )
                        val books = if (intent.getBooleanExtra("darkShelf", false)) {
                            listOf(book, book.copy(id = "garden", title = "Garden notebook", author = "Ada",
                                pdfCoverSource = null))
                        } else listOf(book)
                        val covers = remember { PdfCovers(source.storage) }
                        var showDetails by remember { mutableStateOf(false) }
                        CompositionLocalProvider(LocalPdfCovers provides covers) {
                            if (showDetails) DocumentDetails(
                                book, onBack = { showDetails = false },
                                onRead = { libraryAction = "detail-read:${book.id}" },
                                onListen = { libraryAction = "detail-listen:${book.id}" },
                                onFavorite = { favoriteIds = favorites.toggleFavorite(book.id) },
                                onGenerate = { libraryAction = "detail-generate:${book.id}" }
                            ) else {
                                val tabs = listOf(
                                    app.auloud.player.NavTab("Settings", app.auloud.player.R.drawable.ic_settings, false, true) {
                                        libraryAction = "settings"
                                    }
                                )
                                app.auloud.player.LibraryNavigation(tabs) { openMenu ->
                                    LibraryScreen(
                                        onOpenMenu = openMenu,
                                        state = LibraryUiState(hasPermission = true, books = books,
                                            filter = filter, favoriteBookIds = favoriteIds),
                                        onToggleFavorite = { favoriteIds = favorites.toggleFavorite(it) },
                                        onSelectFilter = { filter = it },
                                        onRescan = {}, onRetryPermission = {},
                                        onBookSelected = { showDetails = true },
                                        onContinueBook = { id, mode -> libraryAction = "$mode:$id" },
                                        onGenerateBook = { libraryAction = "generate:$it" },
                                        savedReaderMode = ReaderMode.Read
                                    )
                                }
                            }
                        }
                    } else if (preview != null) {
                        DocumentImportScreen(
                            ImportUiState.Copying("Numbered pages"), preview, {}, {}, {}, {}
                        )
                    } else if (phase == Phase.Pdf || phase == Phase.Manual) {
                        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
                        val width = if (phase != Phase.Manual) 420.dp else if (landscape) 520.dp else 360.dp
                        OriginalPdfView(source, page, {}, Modifier.width(width), ::observeFrame,
                            onCacheSample = { cacheBytes = it })
                    } else {
                        val sid = word / 5 + 1
                        val start = (word % 5) * 6
                        ChapterContent(
                            ReaderState(
                                chapter = chapter, currentSid = sid, isPlaying = true,
                                spokenRange = StreamTextRange(sid, start, start + 5)
                            ),
                            ReaderFontSize.Medium, ReaderLineSpacing.Normal, false,
                            {}, {}, {}, {}, chapterMarks = marks
                        )
                    }
                }
                LaunchedEffect(phase) {
                    when (phase) {
                        Phase.Reading -> {
                            for (i in 1..150) {
                                word = i
                                delay(28)
                            }
                            delay(350)
                            readingDone = true
                        }
                        Phase.Pdf -> {
                            for (i in 1..24) {
                                page = i
                                delay(145)
                            }
                            for (i in 23 downTo 2) {
                                page = i
                                delay(18)
                            }
                            while (lastPage != 2) delay(25)
                            delay(250)
                            pdfDone = true
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun observeFrame(number: Int, bitmap: Bitmap) {
        pixelWidth = bitmap.width
        pixelHeight = bitmap.height
        val center = bitmap.getPixel(pixelWidth / 2, pixelHeight / 2)
        fidelity = fidelity && center == pageColor(number) && bitmap.getPixel(2, 2) == Color.WHITE
        renderedBytes += bitmap.allocationByteCount
        frameCount++
        lastPage = number
    }

    private fun pageColor(page: Int) = Color.rgb(page * 9 % 256, 80 + page / 256, 150)

    private fun createPdf(file: File, count: Int) {
        val paint = Paint().apply { textSize = 14f }
        val document = PdfDocument()
        try {
            for (number in 1..count) {
                val (width, height) = when {
                    number == 900 -> 6120 to 7920
                    count > 24 && number % 2 == 1 -> 792 to 612
                    else -> 612 to 792
                }
                val sheet = document.startPage(PdfDocument.PageInfo.Builder(width, height, number).create())
                paint.color = Color.BLACK
                repeat(if (intent.getBooleanExtra("speechPreview", false)) 3 else if (count > 24) 1 else 34) {
                    sheet.canvas.drawText("Harbor log $number. The ferry left the lighthouse at dawn.", 40f, 40f + it * 20, paint)
                }
                paint.color = pageColor(number)
                val x = width / 2f
                val y = height / 2f
                sheet.canvas.drawRect(x - width * .075f, y - height * .06f, x + width * .075f, y + height * .06f, paint)
                document.finishPage(sheet)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
    }
}
