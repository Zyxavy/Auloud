package app.auloud.player.storage

import android.os.ParcelFileDescriptor
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.ChapterText
import app.auloud.player.tts.StreamTextRange
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class TimingFile(
    val schema: Int,
    @SerialName("offset_unit") val unit: String,
    @SerialName("chapter_sha256") val textHash: String,
    @SerialName("audio_sha256") val audioHash: String,
    val chapter: Int,
    val sentences: List<TimingRow>
)

@Serializable
private data class TimingRow(val sid: Int, val status: String, val words: List<Word>)

@Serializable
private data class Word(val start: Int, val end: Int, @SerialName("onset_ms") val onset: Long)

private data class SentenceWords(val endMs: Long, val words: List<Word>)

internal class RecordedWords private constructor(private val rows: Map<Int, SentenceWords>) {
    fun at(sid: Int?, positionMs: Long): StreamTextRange? {
        if (sid == null) return null
        val row = rows[sid] ?: return null
        if (positionMs >= row.endMs) return null
        val word = row.words.lastOrNull { it.onset <= positionMs } ?: return null
        return StreamTextRange(sid, word.start, word.end)
    }

    companion object {
        private val format = Json { ignoreUnknownKeys = true }

        fun parse(raw: String, chapter: ChapterText, textHash: String, audioHash: String): RecordedWords {
            val file = format.decodeFromString<TimingFile>(raw)
            require(file.schema == 1 && file.unit == "utf16" && file.chapter == chapter.chapter)
            require(file.textHash == textHash && file.audioHash == audioHash)
            val sentences = chapter.sentencesInOrder()
            require(file.sentences.size == sentences.size)
            val rows = mutableMapOf<Int, SentenceWords>()
            file.sentences.forEachIndexed { index, row ->
                val sentence = sentences[index]
                require(row.sid == sentence.sid)
                if (row.status != "aligned" || row.words.isEmpty()) return@forEachIndexed
                val text = sentence.text
                var previousEnd = 0
                var nextTime = requireNotNull(sentence.startMs)
                val end = requireNotNull(sentence.endMs)
                for (word in row.words) {
                    require(word.onset in nextTime until end)
                    require(word.start >= previousEnd && word.start < word.end && word.end <= text.length)
                    require(!text[word.start].isLowSurrogate() && !text[word.end - 1].isHighSurrogate())
                    nextTime = word.onset + 1
                    previousEnd = word.end
                }
                rows[row.sid] = SentenceWords(end, row.words)
            }
            require(rows.isNotEmpty())
            return RecordedWords(rows)
        }
    }
}

internal class RecordedWordCache(
    directory: File,
    bookId: String,
    private val storage: BundleStorage,
    private val root: String,
    private val info: ChapterInfo,
    private val chapter: ChapterText
) {
    private val target = File(directory, "words-${UUID.nameUUIDFromBytes(bookId.toByteArray())}-${info.index}.json")

    private fun hash(relative: String): String {
        require(relative.isNotBlank() && ".." !in relative.split('/', '\\'))
        val path = "${root.trimEnd('/')}/$relative"
        val input = storage.openInput(path) ?: ParcelFileDescriptor.AutoCloseInputStream(
            requireNotNull(storage.openReadDescriptor(path))
        )
        return input.use { BundleValidator.sha256Hex(it) }
    }

    private fun verified(raw: String) =
        RecordedWords.parse(raw, chapter, hash(info.text), hash(info.audio))

    fun load(): RecordedWords? = if (target.isFile) {
        verified(target.inputStream().use(::readTiming))
    } else null

    fun install(input: InputStream): RecordedWords {
        val raw = readTiming(input)
        val words = verified(raw)
        val temp = File.createTempFile("words-", ".tmp", target.parentFile)
        try {
            temp.writeText(raw)
            check(temp.renameTo(target))
        } finally {
            if (temp.exists()) temp.delete()
        }
        return words
    }

    private fun readTiming(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= 4 * 1024 * 1024)
            bytes.write(buffer, 0, count)
        }
        return bytes.toString("UTF-8")
    }
}
