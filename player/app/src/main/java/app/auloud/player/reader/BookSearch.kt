package app.auloud.player.reader

import app.auloud.player.bundle.BundleParser
import app.auloud.player.bundle.BundleValidator
import app.auloud.player.bundle.ChapterInfo
import app.auloud.player.bundle.ChapterTextLoader
import app.auloud.player.bundle.ChapterTextPdfForm
import app.auloud.player.playback.PlaybackQueue
import app.auloud.player.storage.BundleStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class BookSearchHit(
    val chapterIndex: Int,
    val chapterTitle: String,
    val sid: Int,
    val excerpt: String
)

internal data class BookSearchResults(
    val hits: List<BookSearchHit>,
    val hasText: Boolean,
    val skipped: Int,
    val limited: Boolean
)

internal data class BookSearchPassage(
    val before: List<String>,
    val match: String,
    val after: List<String>,
    val startMs: Long?
)

internal class BookSearch(
    private val storage: BundleStorage,
    private val bundleDir: String,
    private val searchIndex: SearchIndex? = SearchIndex()
) {
    private val mutex = Mutex()
    private val manifestPath = "${bundleDir.trimEnd('/')}/manifest.json"

    suspend fun find(query: String): BookSearchResults? = withContext(Dispatchers.IO) {
        mutex.withLock { scan(query.trim()) }
    }

    private suspend fun scan(term: String): BookSearchResults? {
        val context = currentCoroutineContext()
        if (term.isEmpty()) return BookSearchResults(emptyList(), false, 0, false)
        val chapters = if (searchIndex != null) {
            val list = searchIndex.chapters(storage, manifestPath) ?: return null
            searchIndex.repeatQuery(storage, term)?.let { return it }
            list
        } else {
            chapters() ?: return null
        }
        val paths = ArrayList<String>()
        val hits = ArrayList<BookSearchHit>()
        var skipped = 0
        var hasText = false

        fun finish(limited: Boolean): BookSearchResults {
            val result = BookSearchResults(hits, hasText, skipped, limited)
            searchIndex?.remember(term, paths, result)
            return result
        }

        for ((index, info) in chapters.withIndex()) {
            context.ensureActive()
            val path = BundleValidator.safeJoin(bundleDir, info.text)
            if (path == null) {
                skipped++
                continue
            }
            val loaded = if (searchIndex == null) {
                ChapterTextLoader.load(storage, path)
            } else {
                paths += path
                val entry = searchIndex.lookup(storage, path)
                if (entry != null && !entry.mayContain(term)) {
                    if (entry.hasText) hasText = true
                    continue
                }
                searchIndex.forget(path)
                val raw = ChapterTextLoader.read(storage, path).getOrNull()
                if (raw == null) {
                    skipped++
                    continue
                }
                ChapterTextLoader.parse(path, raw).onSuccess {
                    searchIndex.add(path, SearchIndex.digest(raw), it)
                }
            }
            val chapter = loaded.getOrNull()
            if (chapter == null) {
                if (loaded.exceptionOrNull() !is ChapterTextPdfForm) skipped++
                continue
            }
            for (block in chapter.blocks) {
                for (sentence in block.sentences) {
                    context.ensureActive()
                    if (sentence.text.isNotBlank()) hasText = true
                    val offset = sentence.text.indexOf(term, ignoreCase = true)
                    if (offset < 0) continue
                    if (hits.size == MAX_RESULTS) {
                        return finish(true)
                    }
                    hits += BookSearchHit(index, info.title, sentence.sid, excerpt(sentence.text, offset, 150))
                }
            }
        }
        return finish(false)
    }

    suspend fun passage(hit: BookSearchHit, query: String): BookSearchPassage? = withContext(Dispatchers.IO) {
        val info = chapters()?.getOrNull(hit.chapterIndex) ?: return@withContext null
        val path = BundleValidator.safeJoin(bundleDir, info.text) ?: return@withContext null
        val chapter = ChapterTextLoader.load(storage, path).getOrNull() ?: return@withContext null
        val sentences = chapter.sentencesInOrder()
        val index = sentences.binarySearchBy(hit.sid) { it.sid }
        if (index < 0) return@withContext null
        val match = sentences[index]
        val offset = match.text.indexOf(query.trim(), ignoreCase = true)
        if (offset < 0 || excerpt(match.text, offset, 150) != hit.excerpt) return@withContext null
        BookSearchPassage(
            before = sentences.subList((index - 2).coerceAtLeast(0), index).map { excerpt(it.text, 0, 500) },
            match = excerpt(match.text, offset, 500),
            after = sentences.subList(index + 1, (index + 4).coerceAtMost(sentences.size))
                .map { excerpt(it.text, 0, 500) },
            startMs = if (PlaybackQueue.isRenderedChapter(info)) match.startMs ?: return@withContext null else null
        )
    }

    private fun chapters(): List<ChapterInfo>? = BundleParser.parseFrom(storage, manifestPath)
        .getOrNull()?.chapters?.sortedBy { it.index }

    private fun excerpt(text: String, offset: Int, width: Int): String {
        val start = (offset - width / 3).coerceAtLeast(0)
        val end = (start + width).coerceAtMost(text.length)
        return (if (start > 0) "…" else "") + text.substring(start, end).trim() +
            if (end < text.length) "…" else ""
    }

    companion object {
        private const val MAX_RESULTS = 100
    }
}
