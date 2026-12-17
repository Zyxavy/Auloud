package app.auloud.player.reader

import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.ChapterText
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.storage.BundleStorage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.security.MessageDigest
import java.util.BitSet

/** One filter per chapter, scoped to an open search dialog. A hit still needs exact matching. */
internal class SearchIndex {
    private data class Query(val term: String, val paths: List<String>, val result: BookSearchResults)

    class Entry(val digest: ByteArray, val hasText: Boolean, private val triples: BitSet) {
        fun mayContain(term: String): Boolean {
            // The platform can case-fold supplementary code points as a pair.
            if (term.any { it.isSurrogate() }) return true
            for (i in 2 until term.length) {
                if (!triples[triple(term, i)]) return false
            }
            return true
        }
    }

    private val entries = mutableMapOf<String, Entry>()
    private val buffer = ByteArray(64 * 1024)
    private var manifestDigest: ByteArray? = null
    private var chapters = emptyList<ChapterInfo>()
    private var previous: Query? = null

    suspend fun chapters(storage: BundleStorage, path: String): List<ChapterInfo>? {
        val known = manifestDigest
        if (known != null && unchanged(storage, path, known)) return chapters
        manifestDigest = null
        previous = null
        entries.clear()
        val raw = BundleParser.read(storage, path).getOrNull() ?: return null
        val parsed = BundleParser.parseText(raw).getOrNull() ?: return null
        chapters = parsed.chapters.sortedBy { it.index }
        manifestDigest = digest(raw)
        return chapters
    }

    suspend fun repeatQuery(storage: BundleStorage, term: String): BookSearchResults? {
        val query = previous ?: return null
        previous = null
        if (query.term != term) return null
        for (path in query.paths) {
            if (!unchanged(storage, path, entries.getValue(path).digest)) return null
        }
        previous = query
        return query.result
    }

    fun remember(term: String, paths: List<String>, result: BookSearchResults) {
        if (result.skipped == 0 && paths.all { it in entries }) {
            previous = Query(term, paths, result)
        }
    }

    suspend fun lookup(storage: BundleStorage, path: String): Entry? =
        entries[path]?.takeIf { unchanged(storage, path, it.digest) }

    private suspend fun unchanged(storage: BundleStorage, path: String, expected: ByteArray): Boolean {
        val context = currentCoroutineContext()
        context.ensureActive()
        try {
            val input = storage.openInput(path)
            if (input == null) {
                val raw = ChapterTextLoader.read(storage, path).getOrNull() ?: return false
                return expected.contentEquals(digest(raw))
            }
            input.use {
                val hash = MessageDigest.getInstance("SHA-256")
                var total = 0
                while (true) {
                    context.ensureActive()
                    val count = it.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > BundleValidator.MAX_TEXT_BYTES || count == 0) return false
                    hash.update(buffer, 0, count)
                }
                return expected.contentEquals(hash.digest())
            }
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    }

    fun forget(path: String) {
        entries.remove(path)
    }

    suspend fun add(path: String, digest: ByteArray, chapter: ChapterText) {
        val context = currentCoroutineContext()
        if (entries.size >= MAX_CHAPTERS) return
        val triples = BitSet(BITS)
        var hasText = false
        for (block in chapter.blocks) {
            for (sentence in block.sentences) {
                context.ensureActive()
                val text = sentence.text
                if (text.isNotBlank()) hasText = true
                for (i in 2 until text.length) {
                    if (i % 4096 == 0) context.ensureActive()
                    triples.set(triple(text, i))
                }
            }
        }
        entries[path] = Entry(digest, hasText, triples)
    }

    companion object {
        private const val MAX_CHAPTERS = 1024
        private const val BITS = 16384

        private fun triple(text: String, end: Int): Int {
            var hash = 0
            for (i in end - 2..end) {
                hash = 31 * hash + text[i].uppercaseChar().lowercaseChar().code
            }
            return hash and (BITS - 1)
        }

        fun digest(raw: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
    }
}
