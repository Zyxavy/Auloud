package app.auloud.player.reader

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookSearchBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun pairedSearchBenchmark() {
        if (System.getenv("AULOUD_SEARCH_BENCHMARK") == "1") {
            SearchBenchmark.run(folder.root, ::println)
        }
    }
}
