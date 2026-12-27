package app.auloud.player.reader

import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Test

/** Unlocked PDF9 trial. Times end at the reader's draw callback, before display scanout. */
class PdfJumpDeviceTest {
    @Test
    fun mixedSizeForwardAndReverse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("mixedPages", true)
        val budget = pdfCacheBudget(Runtime.getRuntime().maxMemory())
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var reader: ReaderTrialActivity
            scenario.onActivity { reader = it }
            fun jump(page: Int): Long {
                val start = SystemClock.elapsedRealtime()
                scenario.onActivity { it.manualPage(page) }
                while (reader.lastPage != page) {
                    check(SystemClock.elapsedRealtime() - start < 15_000) { "Timeout on page $page" }
                    SystemClock.sleep(5)
                }
                check(reader.fidelity) { "Wrong page pixels on page $page" }
                check(reader.cacheBytes in 1L..budget)
                return SystemClock.elapsedRealtime() - start
            }
            fun report(line: String) = instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nPDF9 $line\n")
            })
            jump(1)
            // Alternate portrait and landscape. Include the oversized sheet at 900.
            val route = (1..100).map { if (it == 90) 900 else it * 10 - it % 2 }
            repeat(3) { pass ->
                val targets = route + route.dropLast(1).asReversed() + 1
                val times = mutableListOf<Long>()
                var peakPss = 0L
                var peakCache = 0L
                targets.forEachIndexed { index, page ->
                    times += jump(page)
                    peakCache = maxOf(peakCache, reader.cacheBytes)
                    if (index % 10 == 9) peakPss = maxOf(peakPss, Debug.getPss())
                }
                SystemClock.sleep(2_000)
                val handles = File("/proc/self/fd").list()?.size ?: -1
                report("pass=${pass + 1} peak_pss_kb=$peakPss settled_pss_kb=${Debug.getPss()} " +
                    "fd=$handles peak_cache_bytes=$peakCache budget=$budget draw_ms=${times.joinToString(",")}")
            }
        }
    }
}
