package app.auloud.player.reader

import android.content.Context
import app.auloud.player.ingest.MAX_PDF_BYTES
import app.auloud.player.storage.cacheSourceFile
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class PdfSection(val title: String, val page: Int)

internal suspend fun pdfOutline(context: Context, source: OriginalPdfSource): List<PdfSection> {
    PDFBoxResourceLoader.init(context)
    val descriptor = checkNotNull(source.storage.openReadDescriptor(source.path))
    val file = cacheSourceFile(context, descriptor, ".pdf", MAX_PDF_BYTES)
    try {
        PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { document ->
            val first = document.documentCatalog.documentOutline?.firstChild ?: return emptyList()
            val pending = ArrayDeque<PDOutlineItem>()
            pending.add(first)
            val result = mutableListOf<PdfSection>()
            val seen = HashSet<Any>()
            while (pending.isNotEmpty() && seen.size < 4096) {
                currentCoroutineContext().ensureActive()
                val item = pending.removeLast()
                if (!seen.add(item.cosObject)) continue
                item.nextSibling?.let { pending.add(it) }
                item.firstChild?.let { pending.add(it) }
                val target = runCatching { item.findDestinationPage(document) }.getOrNull() ?: continue
                val index = document.pages.indexOf(target)
                if (index >= 0) result.add(PdfSection(item.title.orEmpty(), index + 1))
            }
            return result
        }
    } finally {
        file.delete()
    }
}
