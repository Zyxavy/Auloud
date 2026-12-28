package app.auloud.player.ingest

import android.content.ContextWrapper
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Debug
import android.os.SystemClock.elapsedRealtime
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.library.ImportUiState
import app.auloud.player.library.ImportViewModel
import app.auloud.player.library.isActive
import app.auloud.player.storage.PickedDocument
import app.auloud.player.storage.openPdfPages
import app.auloud.player.storage.renderPage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

class PdfPreviewDeviceTest {
    @Test
    fun firstJumpAndResumeBeforeExtraction() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "pdf-preview-${UUID.randomUUID()}"
        val root = File(app.cacheDir, id)
        check(root.mkdir())
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences(id, mode)
        }
        try {
            val file = BaselineBooks.readerPdf(root, 1000)
            val original = file.readBytes()
            var firstPage = 0
            suspend fun session(
                label: String,
                expectedPage: Int,
                expectedBytes: ByteArray,
                resume: Boolean = true,
                lateChange: Boolean = false,
                cancelComparison: Boolean = false
            ): Int = coroutineScope {
                val comparing = CompletableDeferred<Unit>()
                val proceed = CompletableDeferred<Unit>()
                val picker = PickedDocument(context) {
                    comparing.complete(Unit)
                    proceed.await()
                }
                val uri = if (resume) checkNotNull(picker.recentUri) {
                    "$label expected saved URI, actual null"
                } else Uri.fromFile(file)
                check(uri == Uri.fromFile(file)) { "$label expected ${Uri.fromFile(file)}, actual $uri" }
                val entered = CompletableDeferred<File>()
                val model = ImportViewModel(
                    externalScope = this,
                    runImport = { imported, _, _ ->
                        entered.complete(imported)
                        awaitCancellation()
                    }
                )
                try {
                    val start = elapsedRealtime()
                    check(model.startPicked(file.name, picker.pick(uri, file.name, resume))) {
                        "$label expected start, actual ${model.state.value}"
                    }
                    val preview = model.pdf.combine(model.state) { pdf, state ->
                        check(state !is ImportUiState.Failed) { "$label expected preview, actual $state" }
                        pdf
                    }.filterNotNull().first()
                    check(preview.page == expectedPage) {
                        val prefs = app.getSharedPreferences(id, 0)
                        "$label expected page=$expectedPage, actual page=${preview.page}, " +
                            "savedPage=${prefs.getInt("page", -1)}, savedId=${prefs.getString("id", null)}, " +
                            "stamp=${prefs.getString("stamp", null)}, sourceExists=${file.isFile}"
                    }
                    val source = preview.source
                    openPdfPages(context, source.storage, source.path).use { pages ->
                        check(pages.pageCount == 1000)
                        val initial = frame(pages, preview.page, start, label)
                        check(!entered.isCompleted && model.state.value is ImportUiState.Copying) {
                            "$label expected staging blocked before first frame, actual ${model.state.value}, " +
                                "importEntered=${entered.isCompleted}"
                        }
                        check(!comparing.isCompleted) { "$label compared before rendering" }
                        val prefs = app.getSharedPreferences(id, 0)
                        val oldId = prefs.getString("id", null)
                        preview.shown(preview.page)
                        var displayed = initial
                        if (lateChange || cancelComparison) {
                            comparing.await()
                            check(!entered.isCompleted)
                            if (cancelComparison) {
                                model.cancel()
                                check(model.state.first { !it.isActive } == ImportUiState.Cancelled)
                                check(!entered.isCompleted)
                                return@use initial
                            }
                            proceed.complete(Unit)
                            val fresh = model.pdf.filterNotNull().first { it !== preview }
                            check(fresh.page == 1 && fresh.source.path != source.path)
                            check(!entered.isCompleted)
                            openPdfPages(context, fresh.source.storage, fresh.source.path).use {
                                displayed = frame(it, 1, elapsedRealtime(), "replacement frame")
                            }
                            fresh.shown(1)
                            preview.shown(901)
                            check(prefs.getString("id", null) != oldId && prefs.getInt("page", 0) == 1)
                        } else {
                            proceed.complete(Unit)
                        }
                        val state = model.state.first { it !is ImportUiState.Copying }
                        check(state is ImportUiState.Importing) { "$label expected import, actual $state" }
                        val actual = entered.await().readBytes()
                        check(actual.contentEquals(expectedBytes)) {
                            "$label expected bytes=${expectedBytes.size} hash=${expectedBytes.contentHashCode()}, " +
                                "actual bytes=${actual.size} hash=${actual.contentHashCode()}"
                        }
                        if (resume) return@use displayed

                        firstPage = initial
                        val jump = frame(pages, 900, elapsedRealtime(), "jump")
                        check(jump != initial)
                        check(model.state.value is ImportUiState.Importing)
                        preview.shown(900)
                        jump
                    }
                } catch (e: TimeoutCancellationException) {
                    throw AssertionError(
                        "$label expected page=$expectedPage and staged import, actual page=${model.pdf.value?.page}, " +
                            "state=${model.state.value}, importEntered=${entered.isCompleted}", e
                    )
                } finally {
                    model.cancel()
                }
            }
            withTimeout(60_000) {
                var interruptedPage: Int? = null
                val pick = PickedDocument(context).pick(Uri.fromFile(file), file.name, false)
                val cancelled = CancellationException("Stop during staging")
                try {
                    pick({ bytes ->
                        check(bytes > 0 && bytes < file.length()) {
                            "before cancellation expected partial staging of ${file.length()} bytes, actual $bytes"
                        }
                        throw cancelled
                    }) { preview ->
                        val source = preview.source
                        openPdfPages(context, source.storage, source.path).use { pages ->
                            interruptedPage = frame(pages, 900, elapsedRealtime(), "before cancellation")
                            preview.shown(900)
                        }
                    }
                    error("Copy completed before cancellation")
                } catch (e: CancellationException) {
                    if (e !== cancelled) throw e
                }
                suspend fun resume(label: String, page: Int, bytes: ByteArray, expectedHash: Int) {
                    val actual = session(label, page, bytes)
                    check(actual == expectedHash) { "$label page=$page expected hash=$expectedHash, actual $actual" }
                }
                resume("after cancellation", 900, original, checkNotNull(interruptedPage))

                val saved = session("fresh pick", 1, original, resume = false)
                val prefs = app.getSharedPreferences(id, 0)
                val stamp = checkNotNull(prefs.getString("stamp", null))
                check(session("cancel comparison", 900, original, cancelComparison = true) == saved)
                resume("staged", 900, original, saved)
                check(file.delete())
                resume("offline original", 900, original, saved)

                check(prefs.getString("stamp", null) == stamp)

                // Keep the PDF stream lengths and cross-reference offsets intact.
                val replacement = original.toString(Charsets.ISO_8859_1)
                    .replaceFirst("Page 1 sentence", "Book 1 sentence")
                    .toByteArray(Charsets.ISO_8859_1)
                check(replacement.size == original.size && !replacement.contentEquals(original))
                check(replacement.copyOf(8192).contentEquals(original.copyOf(8192)))
                file.writeBytes(replacement)
                val late = session("late change", 900, replacement, lateChange = true)
                check(late != firstPage)
                check(file.delete())
                resume("offline late change", 1, replacement, late)

                // Restore a saved page 900 and change the header as well as the visible text.
                file.writeBytes(original)
                check(session("restore original", 1, original, resume = false) == saved)
                replacement[7] = '5'.code.toByte()
                file.writeBytes(replacement)
                val changed = session("replacement", 1, replacement)
                check(changed != firstPage) { "replacement expected different bitmap, both hashes=$changed" }
                check(file.delete())
                resume("offline replacement", 1, replacement, changed)
            }
        } finally {
            app.deleteSharedPreferences(id)
            root.deleteRecursively()
        }
    }

    private fun frame(pages: PdfRenderer, page: Int, start: Long, action: String): Int {
        val bitmap = pages.renderPage(page - 1, 900)
        try {
            val ready = elapsedRealtime() - start
            val pss = Debug.getPss()
            val row = IntArray(bitmap.width)
            var ink = 0
            var hash = 1
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for (pixel in row) {
                    if ((pixel and 255) < 128) ink++
                    hash = 31 * hash + pixel
                }
            }
            check(ink in 1 until bitmap.width * bitmap.height)
            Log.i("Auloud", "PDF2 $action page=$page bitmapReadyMs=$ready firstPaint=unmeasured " +
                "pssKiB=$pss bitmapBytes=${bitmap.allocationByteCount} ink=$ink hash=$hash")
            return hash
        } finally {
            bitmap.recycle()
        }
    }
}
