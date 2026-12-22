package app.auloud.player.ingest

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object BaselineBooks {

    private const val PDF_MAX_LINE_CHARS = 76
    private const val PDF_LEFT_X = 54
    private const val PDF_TOP_Y = 738
    private const val PDF_LINE_LEADING = 15
    private const val PDF_PARAGRAPH_EXTRA_GAP = 10
    private const val FIXED_ZIP_TIME_MS = 0L

    private val ADJECTIVES = arrayOf(
        "Northern", "Quiet", "Eastern", "Coastal", "Cedar", "Stone",
        "Amber", "Silver", "Misty", "Granite", "Winter", "Meadow", "Lantern"
    )
    private val PLACES = arrayOf(
        "Harbor", "Station", "Crossing", "Observatory", "Mill", "Lighthouse",
        "Courtyard", "Bridge", "Orchard", "Archive", "Market"
    )
    private val ACTORS = arrayOf(
        "Clara", "Martin", "Eleanor", "Thomas", "Hannah", "Arthur",
        "Miriam", "Samuel", "Nora", "Daniel", "Beatrice"
    )
    private val COMPANIONS = arrayOf(
        "Owen", "Lydia", "Felix", "Grace", "Walter", "Ruth", "Julian"
    )
    private val TOWNS = arrayOf(
        "Alderford", "Brampton", "Clearwater", "Dunmore", "Elmridge", "Fairhaven",
        "Glenwood", "Highcliff", "Irondale", "Kestrel", "Larkspur", "Millbrook", "Northgate"
    )
    private val CONDITIONS = arrayOf(
        "cold river mist", "steady autumn rain", "pale morning light",
        "brisk salt wind", "thin winter frost", "late afternoon sun",
        "low coastal cloud", "clear evening air", "warm valley breeze",
        "bright harbor glare", "quiet twilight haze"
    )
    private val ITEMS = arrayOf(
        "brass compass", "leather notebook", "survey chart", "folding map",
        "signal lantern", "copper key", "painted barometer", "wooden satchel",
        "annotated ledger", "pocket watch", "linen parcel", "timber gauge",
        "waxed folder"
    )
    private val VERBS = arrayOf(
        "checked", "recorded", "inspected", "sorted", "measured", "reviewed", "verified"
    )
    private val CARGO = arrayOf(
        "dry timber", "roasted barley", "wool cloth", "glass jars",
        "iron fittings", "cured salt", "fresh apples", "cedar planks",
        "canvas sails", "clay tiles", "copper wire"
    )

    fun create(dir: File, format: String, count: Int): File {
        require(count > 0) { "count must be positive, got $count" }
        val kind = format.trim().lowercase(Locale.ROOT)
        require(kind == "epub" || kind == "pdf") {
            "Unsupported format '$format' (expected 'epub' or 'pdf')"
        }
        require(dir.isDirectory || dir.mkdirs()) {
            "Cannot create output directory: ${dir.path}"
        }
        val target = File(dir, "baseline-$kind-$count.$kind")
        when (kind) {
            "epub" -> writeEpub(target, count)
            "pdf" -> writePdf(target, count)
        }
        return target
    }

    private fun writeEpub(target: File, count: Int) {
        val digits = maxOf(3, count.toString().length)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zip ->
            writeStoredEntry(zip, "mimetype", "application/epub+zip".toByteArray(Charsets.US_ASCII))
            writeDeflatedEntry(zip, "META-INF/container.xml", containerXml())
            writeDeflatedEntry(zip, "OEBPS/content.opf", contentOpf(count, digits))
            writeDeflatedEntry(zip, "OEBPS/nav.xhtml", navXhtml(count, digits))
            for (index in 1..count) {
                val id = chapterId(index, digits)
                writeDeflatedEntry(zip, "OEBPS/$id.xhtml", chapterXhtml(buildUnit(index)))
            }
        }
    }

    private fun writeStoredEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }.value
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            time = FIXED_ZIP_TIME_MS
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun writeDeflatedEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.DEFLATED
            time = FIXED_ZIP_TIME_MS
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun containerXml(): ByteArray = (
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">\n" +
            "<rootfiles>\n" +
            "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/>\n" +
            "</rootfiles>\n" +
            "</container>\n"
        ).toByteArray(Charsets.UTF_8)

    private fun contentOpf(count: Int, digits: Int): ByteArray {
        val xml = buildString(1024 + count * 120) {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bookid\">\n")
            append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n")
            append("<dc:identifier id=\"bookid\">urn:auloud:baseline:epub:").append(count).append("</dc:identifier>\n")
            append("<dc:title>Baseline EPUB ").append(count).append(" Chapters</dc:title>\n")
            append("<dc:creator>Auloud Baseline Generator</dc:creator>\n")
            append("<dc:language>en</dc:language>\n")
            append("</metadata>\n")
            append("<manifest>\n")
            append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
            for (index in 1..count) {
                val id = chapterId(index, digits)
                append("<item id=\"").append(id).append("\" href=\"").append(id)
                    .append(".xhtml\" media-type=\"application/xhtml+xml\"/>\n")
            }
            append("</manifest>\n")
            append("<spine>\n")
            for (index in 1..count) {
                append("<itemref idref=\"").append(chapterId(index, digits)).append("\" linear=\"yes\"/>\n")
            }
            append("</spine>\n")
            append("</package>\n")
        }
        return xml.toByteArray(Charsets.UTF_8)
    }

    private fun navXhtml(count: Int, digits: Int): ByteArray {
        val xml = buildString(512 + count * 80) {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\" xml:lang=\"en\">\n")
            append("<head><title>Baseline EPUB ").append(count).append(" Chapters</title></head>\n")
            append("<body>\n")
            append("<nav epub:type=\"toc\">\n")
            append("<h1>Contents</h1>\n")
            append("<ol>\n")
            for (index in 1..count) {
                val id = chapterId(index, digits)
                val title = escapeXml(epubChapterTitle(buildUnit(index)))
                append("<li><a href=\"").append(id).append(".xhtml\">").append(title).append("</a></li>\n")
            }
            append("</ol>\n")
            append("</nav>\n")
            append("</body>\n")
            append("</html>\n")
        }
        return xml.toByteArray(Charsets.UTF_8)
    }

    private fun chapterXhtml(unit: UnitText): ByteArray {
        val title = escapeXml(epubChapterTitle(unit))
        val html = buildString(2400) {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<html xmlns=\"http://www.w3.org/1999/xhtml\" xml:lang=\"en\">\n")
            append("<head><title>").append(title).append("</title></head>\n")
            append("<body>\n")
            append("<h1>").append(title).append("</h1>\n")
            append("<p>").append(escapeXml(unit.paragraph1())).append("</p>\n")
            append("<p>").append(unit.paragraph2Xhtml()).append("</p>\n")
            append("<p>").append(escapeXml(unit.paragraph3())).append("</p>\n")
            append("<p>").append(escapeXml(unit.paragraph4())).append("</p>\n")
            append("<p>").append(escapeXml(unit.paragraph5())).append("</p>\n")
            append("</body>\n")
            append("</html>\n")
        }
        return html.toByteArray(Charsets.UTF_8)
    }

    fun readerPdf(dir: File, count: Int, damaged: Boolean = false): File {
        require(count in listOf(20, 100, 1000))
        val suffix = if (damaged) "-damaged" else ""
        return File(dir, "reader-$count$suffix.pdf").also {
            writePdf(it, count, reader = true, damaged = damaged)
        }
    }

    private fun readerStream(page: Int): String {
        if (page == 7) return "q 400 0 0 300 80 300 cm\n" +
            "BI /W 8 /H 8 /BPC 1 /CS /G /F /AHx ID\nFF8181BD8585BDFF>\nEI\nQ"
        return buildString {
            append("BT\n/F1 14 Tf\n")
            fun line(x: Int, y: Int, text: String) {
                append("1 0 0 1 $x $y Tm ($text) Tj\n")
            }
            line(72, 700, "Page $page sentence one begins at the harbor.")
            when (page) {
                4 -> for (x in listOf(72, 320)) {
                    line(x, 640, "Column ${if (x == 72) 1 else 2} begins here.")
                    line(x, 616, "The ferry arrives at noon.")
                }
                5 -> {
                    line(72, 640, "The keeper checks the light-")
                    line(72, 616, "house before dark.")
                }
                6 -> repeat(2) { line(72, 640 - it * 24, "The same bell rings.") }
                else -> for (n in 2..24) {
                    line(72, 724 - n * 24, "Page $page sentence $n follows the river to the sea.")
                }
            }
            append("ET")
        }
    }

    private fun writePdf(target: File, count: Int, reader: Boolean = false, damaged: Boolean = false) {
        val totalObjects = 4 + count * 2
        val offsets = LongArray(totalObjects + 1)
        BufferedOutputStream(FileOutputStream(target)).use { raw ->
            val out = CountingOutputStream(raw)
            out.writeAscii("%PDF-1.4\n")

            offsets[1] = out.bytesWritten
            out.writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

            offsets[2] = out.bytesWritten
            out.writeAscii("2 0 obj\n<< /Type /Pages /Kids [")
            for (page in 1..count) {
                if (page > 1) out.writeAscii(" ")
                out.writeAscii("${5 + (page - 1) * 2} 0 R")
            }
            out.writeAscii("] /Count $count >>\nendobj\n")

            offsets[3] = out.bytesWritten
            out.writeAscii(
                "3 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica " +
                    "/Encoding /WinAnsiEncoding >>\nendobj\n"
            )

            offsets[4] = out.bytesWritten
            val title = escapePdfString("Baseline PDF $count Pages")
            out.writeAscii(
                "4 0 obj\n<< /Title ($title) /Author (Auloud Baseline Generator) >>\nendobj\n"
            )

            for (page in 1..count) {
                val pageObj = 5 + (page - 1) * 2
                val streamObj = pageObj + 1
                val box = when {
                    reader && page == 2 -> "[0 0 540 840] /Rotate 90"
                    reader && page == 3 -> "[0 0 612 792] /CropBox [36 48 552 744]"
                    else -> "[0 0 612 792]"
                }
                offsets[pageObj] = out.bytesWritten
                out.writeAscii(
                    "$pageObj 0 obj\n" +
                        "<< /Type /Page /Parent 2 0 R /MediaBox $box " +
                        "/Resources << /Font << /F1 3 0 R >> >> /Contents $streamObj 0 R >>\n" +
                        "endobj\n"
                )

                val stream = if (reader) readerStream(page) else buildPdfPageStream(page)
                val streamBytes = stream.toByteArray(Charsets.US_ASCII)
                val filter = if (damaged && page == count - 1) "/Filter /FlateDecode " else ""
                offsets[streamObj] = out.bytesWritten
                out.writeAscii("$streamObj 0 obj\n<< ${filter}/Length ${streamBytes.size} >>\nstream\n")
                out.writeBytes(streamBytes)
                out.writeAscii("\nendstream\nendobj\n")
            }

            val xrefOffset = out.bytesWritten
            out.writeAscii("xref\n0 ${totalObjects + 1}\n")
            out.writeAscii("0000000000 65535 f \n")
            for (objId in 1..totalObjects) {
                out.writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[objId]))
            }
            out.writeAscii(
                "trailer\n<< /Size ${totalObjects + 1} /Root 1 0 R /Info 4 0 R >>\n" +
                    "startxref\n$xrefOffset\n%%EOF\n"
            )
        }
    }

    private fun buildPdfPageStream(page: Int): String {
        val unit = buildUnit(page)
        val heading = if ((page - 1) % PdfStructure.PAGES_PER_CHAPTER == 0) {
            val chapterNo = (page - 1) / PdfStructure.PAGES_PER_CHAPTER + 1
            "Chapter $chapterNo: The ${unit.adjective} ${unit.place}."
        } else {
            "Section $page: Notes at ${unit.town}."
        }
        val paragraphs = listOf(
            heading,
            unit.paragraph1(),
            unit.paragraph2Plain(),
            unit.paragraph3(),
            unit.paragraph4(),
            unit.paragraph5()
        )
        val sb = StringBuilder(2400)
        sb.append("BT\n/F1 11 Tf\n")
        var y = PDF_TOP_Y
        for ((paraIndex, paragraph) in paragraphs.withIndex()) {
            if (paraIndex > 0) y -= PDF_PARAGRAPH_EXTRA_GAP
            for (line in wrapLines(paragraph, PDF_MAX_LINE_CHARS)) {
                sb.append("1 0 0 1 ").append(PDF_LEFT_X).append(' ').append(y).append(" Tm\n(")
                sb.append(escapePdfString(line))
                sb.append(") Tj\n")
                y -= PDF_LINE_LEADING
            }
        }
        sb.append("ET")
        return sb.toString()
    }

    private fun wrapLines(text: String, maxChars: Int): List<String> {
        val words = text.split(' ')
        val lines = ArrayList<String>()
        val current = StringBuilder()
        for (word in words) {
            if (word.isEmpty()) continue
            if (current.isEmpty()) {
                current.append(word)
            } else if (current.length + 1 + word.length <= maxChars) {
                current.append(' ').append(word)
            } else {
                lines.add(current.toString())
                current.setLength(0)
                current.append(word)
            }
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines
    }

    private fun chapterId(index: Int, digits: Int): String =
        "ch" + index.toString().padStart(digits, '0')

    private fun epubChapterTitle(unit: UnitText): String =
        "Chapter ${unit.index}: The ${unit.adjective} ${unit.place}"

    private fun buildUnit(index: Int): UnitText {
        val zero = index - 1
        return UnitText(
            index = index,
            adjective = ADJECTIVES[zero % ADJECTIVES.size],
            place = PLACES[zero % PLACES.size],
            actor = ACTORS[((zero % ACTORS.size) * 3) % ACTORS.size],
            companion = COMPANIONS[zero % COMPANIONS.size],
            town = TOWNS[zero % TOWNS.size],
            nextTown = TOWNS[index % TOWNS.size],
            condition = CONDITIONS[((zero % CONDITIONS.size) * 2) % CONDITIONS.size],
            item = ITEMS[((zero % ITEMS.size) * 5) % ITEMS.size],
            verb = VERBS[zero % VERBS.size],
            cargo = CARGO[((zero % CARGO.size) * 4) % CARGO.size]
        )
    }

    private fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun escapePdfString(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '\\' -> append("\\\\")
                '(' -> append("\\(")
                ')' -> append("\\)")
                else -> append(ch)
            }
        }
    }

    private class CountingOutputStream(private val out: OutputStream) {
        var bytesWritten: Long = 0L
            private set

        fun writeAscii(text: String) {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            out.write(bytes)
            bytesWritten += bytes.size
        }

        fun writeBytes(bytes: ByteArray) {
            out.write(bytes)
            bytesWritten += bytes.size
        }
    }

    private data class UnitText(
        val index: Int,
        val adjective: String,
        val place: String,
        val actor: String,
        val companion: String,
        val town: String,
        val nextTown: String,
        val condition: String,
        val item: String,
        val verb: String,
        val cargo: String
    ) {
        fun paragraph1(): String =
            "On day $index of the survey, $actor arrived at the ${adjective.lowercase(Locale.ROOT)} " +
                "${place.lowercase(Locale.ROOT)} outside $town under $condition. " +
                "The gravel lane beside the canal still held shallow puddles from the previous night, " +
                "and wooden carts waited near the stone archway for the morning bell. " +
                "Carrying the $item, $actor crossed the yard and opened the main doors before the first ferry reached the lower pier."

        fun paragraph2Plain(): String =
            "Inside the long hall, timber shelves lined both walls from the entrance steps to the narrow windows overlooking the water. " +
                "$actor $verb each manifest carefully, pausing over the $cargo shipment that had traveled upriver from $nextTown earlier in the week. " +
                "Every wooden crate carried a painted route mark, and the clerk had stacked the incoming bundles neatly beside the brass scale."

        fun paragraph2Xhtml(): String =
            "Inside the long hall, timber shelves lined both walls from the entrance steps to the narrow windows overlooking the water. " +
                "${escapeXml(actor)} ${escapeXml(verb)} each manifest carefully, pausing over the <em>${escapeXml(cargo)}</em> shipment " +
                "that had traveled upriver from ${escapeXml(nextTown)} earlier in the week. " +
                "Every wooden crate carried a painted route mark, and the clerk had stacked the incoming bundles neatly beside the brass scale."

        fun paragraph3(): String =
            "\"We should finish checking section $index before the afternoon tide turns along the breakwater,\" " +
                "said $companion from the upper landing. " +
                "\"The boatmen from $nextTown expect the signed receipts once the wagons clear the bridge.\" " +
                "$actor folded the $item beside the inkwell and nodded toward the doorway. " +
                "\"Everything on the upper shelves matches the harbor tally, so we can seal the dispatch before noon,\" replied $actor."

        fun paragraph4(): String =
            "Before midday, $actor and $companion walked down to the eastern dock where Mr. Holloway supervised " +
                "the loading of $cargo onto two flat barges. " +
                "A gentle current carried dry reeds past the pilings while crews tightened the hemp ropes around the forward cleats. " +
                "From the hillside road above $town, a stone clock tower struck the half hour and echoed across the open channel."

        fun paragraph5(): String =
            "By late afternoon, the ledger for unit $index stood complete with every route note copied onto clean parchment. " +
                "$companion bolted the timber shutters against the $condition while $actor banked the stove and latched the courtyard gate. " +
                "Tomorrow the route would continue past $nextTown, leaving record $index safely stored inside the cedar chest."
    }
}
