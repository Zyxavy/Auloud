package app.auloud.player.bundle

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusBundleTest {
    private val dir = File("../../spec/fixtures/rendered-opus-golden")
    private val raw = File(dir, "manifest.json").readText()
    private val manifest = BundleParser.parseText(raw).getOrThrow()
    private val entry = manifest.chapters.single()
    private val audio = File(dir, entry.audio).readBytes()
    private val text = File(dir, entry.text).readText()

    @Test
    fun importKeepsNamedSpeakersAndMeasuresTrimmedAudio() {
        assertEquals(emptyList<String>(), BundleValidator.validateBundle(dir))
        assertNull(manifest.source?.file)
        assertEquals(true, manifest.source?.omitted)
        val chapter = ChapterTextLoader.parse(entry.text, text).getOrThrow()
        assertEquals(listOf("Ana", "Ben"), chapter.sentencesInOrder().map { it.speaker })
        assertEquals(1000L, OggOpus.durationMs(audio.inputStream()))
        for (duration in listOf(949L, 950L, 1050L, 1051L)) {
            val book = manifest.copy(chapters = listOf(entry.copy(durationMs = duration)))
            assertEquals(duration in 950L..1050L, BundleValidator.validate(dir, book).isEmpty())
        }
    }

    @Test
    fun chapterVersionDurationAndCodecMustAgree() {
        for (bad in listOf(text.replace("1.3", "1.2"), text.replace("1000", "1051"))) {
            val errors = BundleValidator.validate(dir, manifest, readText = { bad })
            assertTrue(errors.any { entry.text in it })
        }
        val mp3 = manifest.copy(audio = AudioInfo())
        assertTrue(BundleValidator.validate(dir, mp3).any { entry.audio in it })
        val range = manifest.copy(chapters = listOf(entry.copy(sourceIndex = 3)))
        val rangeText = text.replaceFirst("{", """{"source_index":3,""")
        assertTrue(BundleValidator.validate(dir, range, readText = { rangeText }).isEmpty())
    }

    @Test
    fun omissionIsIndependentOfCodec() {
        val chapter = entry.copy(audio = "audio/ch001.mp3")
        val book = manifest.copy(audio = AudioInfo(), chapters = listOf(chapter))
        val errors = BundleValidator.validate("root", book, exists = { it == "root/${chapter.audio}" },
            hashSource = true, openInput = { error("no original to verify") })
        assertTrue(errors.toString(), errors.isEmpty())
        val invalid = book.copy(audio = manifest.audio?.copy(format = "mp3"))
        assertTrue(BundleValidator.validate("root", invalid, exists = { it.endsWith(".mp3") }).isNotEmpty())
    }

    @Test
    fun omissionIsExplicitAndExclusive() {
        for (value in listOf("false", "null", "1", "\"true\"", "true, \"file\": null", "true, \"file\": \"source/book.epub\"")) {
            assertTrue(value, BundleParser.parseText(raw.replace("\"omitted\": true", "\"omitted\": $value")).isFailure)
        }
        assertTrue(BundleParser.parseText(raw.replace("1.3", "1.2")).isFailure)
        for (source in listOf(null, SourceInfo(), SourceInfo(sha256 = "a".repeat(64)),
            SourceInfo(omitted = true), SourceInfo(omitted = true, sha256 = "x".repeat(64)))) {
            assertTrue(BundleValidator.validate(dir, manifest.copy(source = source)).any { "source" in it })
        }
        val unexpected = BundleValidator.validate(dir.path, manifest, exists = { it.endsWith("/source") || File(it).isFile })
        assertTrue(unexpected.any { "source/" in it })
    }

    @Test
    fun includedSourceVerifiedOnImport() {
        val source = SourceInfo("source/book.epub", "a".repeat(64))
        val book = manifest.copy(source = source)
        val missing = BundleValidator.validate(dir, book, hashSource = true)
        assertTrue(missing.any { "file missing" in it })
        val wrong = BundleValidator.validate(dir.path, book, exists = { true }, hashSource = true,
            openInput = { if (it.endsWith(".epub")) "wrong".byteInputStream() else audio.inputStream() })
        assertTrue(wrong.any { "sha256 mismatch" in it })
    }

    @Test
    fun malformedOrTruncatedStreamsFailAtImport() {
        val corrupt = audio.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        for (bytes in listOf(audio.copyOf(20), audio.copyOf(audio.lastIndex), audio + audio, corrupt,
            editedPage(0, 28 + 9, 2), // stereo OpusHead
            editedPage(2, 27 + 50, 0), // SILK 10 ms
            editedPage(2, 27 + 50, 108), // stereo packet
            editedPage(2, 6, 1), // wrong granule
            editedPage(2, 14, 1))) { // second logical stream
            val errors = BundleValidator.validate(dir.path, manifest, openInput = { bytes.inputStream() })
            assertTrue(errors.any { "audio file invalid" in it && entry.audio in it })
        }
    }

    // Recalculate the checksum after editing the shared fixture so each malformed packet
    // exercises its own rule even when the container is intact.
    private fun editedPage(number: Int, offset: Int, value: Int): ByteArray {
        val bytes = audio.clone()
        var start = 0
        fun next(): Int {
            val body = start + 27 + (bytes[start + 26].toInt() and 255)
            return body + (start + 27 until body).sumOf { bytes[it].toInt() and 255 }
        }
        repeat(number) { start = next() }
        bytes[start + offset] = value.toByte()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(start + 22, 0)
        var crc = 0
        for (i in start until next()) {
            crc = crc xor (bytes[i].toInt() shl 24)
            repeat(8) { crc = (crc shl 1) xor if (crc < 0) 0x04c11db7 else 0 }
        }
        buffer.putInt(start + 22, crc)
        return bytes
    }
}
