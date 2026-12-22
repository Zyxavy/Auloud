package app.auloud.player.library

import app.auloud.player.ingest.IngestOutcome
import app.auloud.player.ingest.PickedFile
import app.auloud.player.reader.OriginalPdfSource
import app.auloud.player.storage.FileBundleStorage
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PdfPreviewTest {
    @get:Rule val temp = TemporaryFolder()

    private fun driver(run: RunImport) =
        ImportViewModel(run, Dispatchers.Unconfined, CoroutineScope(Dispatchers.Unconfined))

    @Test
    fun blockedExtractionAllowsLatePageAndRestartAtLastFrame() {
        val local = temp.newFile("preview.pdf")
        val source = OriginalPdfSource(FileBundleStorage(), local.path)
        var saved = 1
        var imports = 0
        val pick: PickDocument = { _, show ->
            show(PdfPreview(source, saved) { saved = it })
            local
        }
        val vm = driver { _, _, _ ->
            imports++
            awaitCancellation()
        }
        vm.startPicked("book.pdf", pick)
        val reader = requireNotNull(vm.pdf.value)
        assertEquals(1, reader.page)
        assertEquals(0, imports)
        reader.shown(1)
        assertEquals(1, imports)
        reader.shown(900)
        assertEquals(900, saved)
        assertTrue(vm.state.value is ImportUiState.Importing)
        assertFalse(vm.startPicked("other.pdf", pick))
        vm.onCleared()
        assertTrue(local.exists())

        val restarted = driver { _, _, _ ->
            imports++
            IngestOutcome.Failed(listOf("Damaged text"))
        }
        restarted.startPicked("book.pdf", pick)
        val resumed = requireNotNull(restarted.pdf.value)
        assertEquals(900, resumed.page)
        assertEquals(1, imports)
        resumed.shown(900)
        assertTrue(restarted.state.value is ImportUiState.Failed)
        assertTrue(local.exists())
        resumed.shown(901)
        assertEquals(901, saved)
    }

    @Test
    fun lostAccessAndLowSpaceCanRetryWithoutPublishing() {
        var attempts = 0
        val vm = driver { _, _, _ -> error("Unexpected import") }
        vm.startPicked("book.pdf") { progress, _ ->
            attempts++
            if (attempts == 1) throw SecurityException("Access revoked")
            progress(8192)
            if (attempts == 2) throw IOException("No space")
            awaitCancellation()
        }
        assertTrue(vm.state.value is ImportUiState.Failed)
        assertTrue(vm.retry())
        assertTrue(vm.state.value is ImportUiState.Failed)
        assertTrue(vm.retry())
        assertEquals(ImportUiState.Copying("book.pdf", 8192), vm.state.value)
        vm.cancel()
        assertEquals(ImportUiState.Cancelled, vm.state.value)
    }

    @Test
    fun cancellingBeforeFirstFrameNeverStartsImport() {
        val local = temp.newFile("protected.pdf")
        val vm = driver { _, _, _ -> error("Unexpected import") }
        vm.startPicked("protected.pdf") { _, show ->
            show(PdfPreview(OriginalPdfSource(FileBundleStorage(), local.path), 33) {})
            local
        }
        vm.cancel()
        assertEquals(ImportUiState.Cancelled, vm.state.value)
        assertTrue(local.exists())
        assertEquals(33, vm.pdf.value?.page)
    }

    @Test
    fun cancelledCopyRemovesPartialFileEvenAtEndOfStream() = runBlocking {
        val part = temp.newFile("private.part")
        val input = "%PDF-test".byteInputStream()
        val job = launch {
            PickedFile.copyWithProgress(input, null, "book.pdf", null, { cancel() }) { part }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(part.exists())
    }
}
