package app.auloud.player.reader

import app.auloud.player.storage.FileBundleStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.measureNanoTime

internal object SearchBenchmark {
    fun run(root: File, report: (String) -> Unit) = runBlocking {
        val bookDir = File(root, "large-book")
        val storage = FileBundleStorage()
        writeBook(storage, bookDir)

        val baseline = BookSearch(storage, bookDir.absolutePath, null)
        val candidate = BookSearch(storage, bookDir.absolutePath)
        val originalBytes = directoryBytes(root)
        val peakHeap = startHeapSampler()
        try {
            val expected = checkNotNull(baseline.find("rareneedle"))
            assertEquals(3, expected.hits.size)
            peakHeap.first.set(usedHeapBytes())
            val build = timedFind(candidate, "rareneedle")
            assertEquals(expected, build.second)
            assertEquals(originalBytes, directoryBytes(root))
            report("AULOUD_BUILD_MS=${toMillis(build.first)} build_heap_bytes=${peakHeap.first.get()}")
            for ((term, count) in TERMS + ("alternating" to 0)) {
                val alternating = term == "alternating"
                repeat(3) {
                    val reference = checkNotNull(baseline.find(term))
                    assertEquals(count, reference.hits.size)
                    assertEquals(0, reference.skipped)
                    assertEquals(reference, candidate.find(term))
                }
                val baselineNanos = mutableListOf<Long>()
                val candidateNanos = mutableListOf<Long>()
                var baselinePeak = 0L
                var candidatePeak = 0L
                suspend fun measure(search: BookSearch, query: String): Pair<Long, BookSearchResults?> {
                    peakHeap.first.set(usedHeapBytes())
                    val measured = timedFind(search, query)
                    val peak = maxOf(usedHeapBytes(), peakHeap.first.get())
                    if (search === baseline) baselinePeak = maxOf(baselinePeak, peak)
                    else candidatePeak = maxOf(candidatePeak, peak)
                    return measured
                }
                repeat(PAIRS) { pair ->
                    val firstIsBaseline = pair % 2 == 0
                    val first = if (firstIsBaseline) baseline else candidate
                    val second = if (firstIsBaseline) candidate else baseline
                    val query = if (alternating) "missingneedle$pair" else term
                    val firstTime = measure(first, query)
                    val secondTime = measure(second, query)
                    if (firstIsBaseline) {
                        baselineNanos += firstTime.first
                        candidateNanos += secondTime.first
                    } else {
                        candidateNanos += firstTime.first
                        baselineNanos += secondTime.first
                    }
                    assertEquals("$term pair $pair", firstTime.second, secondTime.second)
                }
                val diskBytes = directoryBytes(root) - originalBytes
                report(
                    "AULOUD_SEARCH_BENCH term=$term pairs=$PAIRS " +
                        "baseline_ms=${baselineNanos.map(::toMillis)} " +
                        "candidate_ms=${candidateNanos.map(::toMillis)} " +
                        "baseline_disk_bytes=0 candidate_disk_bytes=$diskBytes " +
                        "baseline_heap_bytes=$baselinePeak candidate_heap_bytes=$candidatePeak"
                )
            }
        } finally {
            peakHeap.second.set(true)
            peakHeap.third.join()
        }
    }

    private fun writeBook(storage: FileBundleStorage, bookDir: File) {
        val chapters = (1..CHAPTERS).joinToString(",") { index ->
            """{"index":$index,"title":"Chapter $index","text":"text/ch${index.toString().padStart(3, '0')}.json"}"""
        }
        storage.writeText(
            File(bookDir, "manifest.json").absolutePath,
            """{"spec_version":"2.0","id":"benchmark-book","title":"Search benchmark","type":"epub",""" +
                """"render_state":"none","chapters":[$chapters]}"""
        )
        for (chapter in 1..CHAPTERS) {
            val sentences = (1..SENTENCES_PER_CHAPTER).joinToString(",") { sid ->
                val rare = if (RARE[chapter] == sid) " rareneedle" else ""
                val text = "The commonneedle traveler reached chapter $chapter sentence $sid$rare."
                """{"sid":$sid,"speaker":"narrator","text":"$text"}"""
            }
            val json = """{"spec_version":"2.0","chapter":$chapter,"title":"Chapter $chapter",""" +
                """"blocks":[{"id":1,"type":"para","sentences":[$sentences]}]}"""
            storage.writeText(
                File(bookDir, "text/ch${chapter.toString().padStart(3, '0')}.json").absolutePath,
                json
            )
        }
    }

    private suspend fun timedFind(search: BookSearch, term: String): Pair<Long, BookSearchResults?> {
        var result: BookSearchResults? = null
        val elapsed = measureNanoTime { result = search.find(term) }
        checkNotNull(result) { "Search unexpectedly returned null for '$term'" }
        return elapsed to result
    }

    private fun startHeapSampler(): Triple<AtomicLong, AtomicBoolean, Thread> {
        val peak = AtomicLong(usedHeapBytes())
        val stop = AtomicBoolean(false)
        val thread = Thread {
            while (!stop.get()) {
                peak.accumulateAndGet(usedHeapBytes()) { current, observed -> maxOf(current, observed) }
                try {
                    Thread.sleep(1)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }.apply { isDaemon = true; name = "search-benchmark-heap-sampler"; start() }
        return Triple(peak, stop, thread)
    }

    private fun usedHeapBytes(): Long {
        val runtime = Runtime.getRuntime()
        return runtime.totalMemory() - runtime.freeMemory()
    }

    private fun directoryBytes(directory: File): Long =
        if (directory.isDirectory) directory.walkTopDown().filter(File::isFile).sumOf(File::length) else 0L

    private fun toMillis(nanos: Long): Double = nanos / 1_000_000.0

    private const val CHAPTERS = 60
    private const val SENTENCES_PER_CHAPTER = 500
    private const val PAIRS = 9
    private val RARE = mapOf(17 to 211, 42 to 119, 58 to 403)
    private val TERMS = mapOf("commonneedle" to 100, "rareneedle" to 3, "missingneedle" to 0)
}
