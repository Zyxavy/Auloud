package app.auloud.player.reader

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

class ReaderPerformanceTest {
    private class FrameCollector {
        val durationsNs = ArrayList<Long>(512)
        var callbackDrops = 0L
        var invalidDurationFrames = 0L
        var accepting = true
    }

    private data class ArtSnapshot(
        val gcCount: Long?,
        val gcTimeMs: Long?,
        val blockingGcCount: Long?,
        val blockingGcTimeMs: Long?,
        val bytesAllocated: Long?,
        val bytesFreed: Long?,
    )

    private data class PhaseReport(
        val completed: Boolean,
        val durationMs: Long,
        val refreshRateHz: Double,
        val frameBudgetNs: Double,
        val frameDurationsNs: List<Long>,
        val callbackDropCount: Long,
        val invalidDurationFrames: Long,
        val pssStartKb: Long,
        val pssPeakKb: Long,
        val pssEndKb: Long,
        val pssSampleCount: Int,
        val artBefore: ArtSnapshot,
        val artAfter: ArtSnapshot,
    ) {
        fun toJson(): JSONObject {
            val sorted = frameDurationsNs.sorted()
            var jankFrames = 0L
            var estimatedMissedVsyncs = 0L
            for (durationNs in frameDurationsNs) {
                if (durationNs.toDouble() > frameBudgetNs) {
                    jankFrames++
                    val missed = (ceil(durationNs.toDouble() / frameBudgetNs).toLong() - 1L).coerceAtLeast(1L)
                    estimatedMissedVsyncs += missed
                }
            }
            val rawDurations = JSONArray().apply {
                for (durationNs in frameDurationsNs) put(durationNs)
            }
            val art = JSONObject()
                .put("gc_count_delta", deltaOrNull(artBefore.gcCount, artAfter.gcCount))
                .put("gc_time_ms_delta", deltaOrNull(artBefore.gcTimeMs, artAfter.gcTimeMs))
                .put("blocking_gc_count_delta", deltaOrNull(artBefore.blockingGcCount, artAfter.blockingGcCount))
                .put("blocking_gc_time_ms_delta", deltaOrNull(artBefore.blockingGcTimeMs, artAfter.blockingGcTimeMs))
                .put("bytes_allocated_delta", deltaOrNull(artBefore.bytesAllocated, artAfter.bytesAllocated))
                .put("bytes_freed_delta", deltaOrNull(artBefore.bytesFreed, artAfter.bytesFreed))
            return JSONObject()
                .put("completed", completed)
                .put("duration_ms", durationMs)
                .put("refresh_rate_hz", refreshRateHz)
                .put("frame_budget_ns", frameBudgetNs.roundToLong())
                .put("frame_count", frameDurationsNs.size)
                .put("jank_frame_count", jankFrames)
                .put("estimated_missed_vsyncs", estimatedMissedVsyncs)
                .put("callback_drop_count", callbackDropCount)
                .put("invalid_duration_frames", invalidDurationFrames)
                .put("frame_p50_ms", percentileNs(sorted, 0.50) / 1e6)
                .put("frame_p90_ms", percentileNs(sorted, 0.90) / 1e6)
                .put("frame_p95_ms", percentileNs(sorted, 0.95) / 1e6)
                .put("frame_p99_ms", percentileNs(sorted, 0.99) / 1e6)
                .put("frame_max_ms", sorted.last() / 1e6)
                .put("frame_durations_ns", rawDurations)
                .put("pss_start_kb", pssStartKb)
                .put("pss_peak_kb", pssPeakKb)
                .put("pss_end_kb", pssEndKb)
                .put("pss_sample_count", pssSampleCount)
                .put("art", art)
        }
    }

    @Test(timeout = 90_000)
    fun measureReadingAndPdfPerformance() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ReaderPerformanceTest probes must run off the main thread"
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        check(packageName == EXPECTED_PACKAGE) {
            "Expected $EXPECTED_PACKAGE, got $packageName"
        }

        val metricsThread = HandlerThread("reader-frame-metrics")
        metricsThread.start()
        val metricsHandler = Handler(metricsThread.looper)

        try {
            ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
                Thread.sleep(SETTLE_AFTER_LAUNCH_MS)

                val reading = measurePhase(
                    scenario = scenario,
                    metricsHandler = metricsHandler,
                    name = "reading",
                    startAction = { it.startReading() },
                    isDone = { it.readingDone },
                )
                Thread.sleep(SETTLE_BETWEEN_PHASES_MS)

                val pdf = measurePhase(
                    scenario = scenario,
                    metricsHandler = metricsHandler,
                    name = "pdf",
                    startAction = { it.startPdf() },
                    isDone = { it.pdfDone },
                )

                val payload = JSONObject()
                    .put("format", "reader_performance_p7")
                    .put("status", "pass")
                    .put("package", packageName)
                    .put("device_model", Build.MODEL)
                    .put("sdk_int", Build.VERSION.SDK_INT)
                    .put("refresh_rate_hz", reading.refreshRateHz)
                    .put("frame_budget_ns", reading.frameBudgetNs.roundToLong())
                    .put(
                        "phases",
                        JSONObject()
                            .put("reading", reading.toJson())
                            .put("pdf", pdf.toJson()),
                    )

                scenario.onActivity {
                    check(it.lastPage == 2 && it.fidelity && it.frameCount >= 10)
                    payload.put("pages", it.frameCount)
                        .put("rendered_bytes", it.renderedBytes)
                        .put("width", it.pixelWidth)
                        .put("height", it.pixelHeight)
                }
                instrumentation.sendStatus(
                    0,
                    Bundle().apply {
                        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nP7_RESULT $payload\n")
                    },
                )
            }
        } finally {
            metricsThread.quitSafely()
        }
    }

    private fun measurePhase(
        scenario: ActivityScenario<ReaderTrialActivity>,
        metricsHandler: Handler,
        name: String,
        startAction: (ReaderTrialActivity) -> Unit,
        isDone: (ReaderTrialActivity) -> Boolean,
    ): PhaseReport {
        val collector = FrameCollector()
        val listener = Window.OnFrameMetricsAvailableListener { _, frameMetrics, dropCount ->
            if (!collector.accepting) return@OnFrameMetricsAvailableListener
            if (dropCount > 0) collector.callbackDrops += dropCount.toLong()
            val totalNs = frameMetrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (totalNs >= 0L) {
                collector.durationsNs.add(totalNs)
            } else {
                collector.invalidDurationFrames++
            }
        }

        val artBefore = captureArtStats()
        val pssStartKb = Debug.getPss()
        var pssPeakKb = pssStartKb
        var pssSamples = 1
        var activityRef: ReaderTrialActivity? = null
        var refreshRateHz = 0f
        var startElapsedMs = 0L
        var attached = false
        var completed = false
        var endElapsedMs = 0L

        try {
            scenario.onActivity { activity ->
                check(!isDone(activity)) { "Phase $name was already done before starting" }
                activityRef = activity
                refreshRateHz = displayRefreshRateHz(activity)
                activity.window.addOnFrameMetricsAvailableListener(listener, metricsHandler)
                attached = true
                startElapsedMs = SystemClock.elapsedRealtime()
                startAction(activity)
            }

            val activity = checkNotNull(activityRef) { "Phase $name did not resolve ReaderTrialActivity" }
            check(refreshRateHz.isFinite() && refreshRateHz > 0f) {
                "Invalid display refresh rate for phase $name: $refreshRateHz"
            }

            val deadlineMs = startElapsedMs + PHASE_TIMEOUT_MS
            var nextPssAtMs = startElapsedMs + PSS_SAMPLE_INTERVAL_MS
            while (SystemClock.elapsedRealtime() < deadlineMs) {
                if (isDone(activity)) {
                    completed = true
                    break
                }
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs >= nextPssAtMs) {
                    val sampleKb = Debug.getPss()
                    if (sampleKb > pssPeakKb) pssPeakKb = sampleKb
                    pssSamples++
                    nextPssAtMs = nowMs + PSS_SAMPLE_INTERVAL_MS
                }
                val remainingMs = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (remainingMs > 0L) {
                    Thread.sleep(minOf(POLL_INTERVAL_MS, remainingMs))
                }
            }
            if (!completed) {
                completed = isDone(activity)
            }
            endElapsedMs = SystemClock.elapsedRealtime()
        } finally {
            if (attached) {
                scenario.onActivity { activity ->
                    try {
                        activity.window.removeOnFrameMetricsAvailableListener(listener)
                    } catch (_: IllegalArgumentException) {
                        // Listener already detached.
                    }
                }
                freezeAndDrain(metricsHandler, collector)
            }
        }

        val pssEndKb = Debug.getPss()
        if (pssEndKb > pssPeakKb) pssPeakKb = pssEndKb
        pssSamples++
        val artAfter = captureArtStats()

        check(completed) {
            "Phase $name timed out after ${PHASE_TIMEOUT_MS}ms without signaling completion"
        }
        check(collector.durationsNs.isNotEmpty()) {
            "Phase $name completed without capturing any FrameMetrics frames"
        }

        val rateHz = refreshRateHz.toDouble()
        return PhaseReport(
            completed = completed,
            durationMs = (endElapsedMs - startElapsedMs).coerceAtLeast(0L),
            refreshRateHz = rateHz,
            frameBudgetNs = 1_000_000_000.0 / rateHz,
            frameDurationsNs = collector.durationsNs,
            callbackDropCount = collector.callbackDrops,
            invalidDurationFrames = collector.invalidDurationFrames,
            pssStartKb = pssStartKb,
            pssPeakKb = pssPeakKb,
            pssEndKb = pssEndKb,
            pssSampleCount = pssSamples,
            artBefore = artBefore,
            artAfter = artAfter,
        )
    }

    private fun freezeAndDrain(handler: Handler, collector: FrameCollector) {
        val latch = CountDownLatch(1)
        check(
            handler.post {
                collector.accepting = false
                latch.countDown()
            },
        ) { "FrameMetrics handler thread stopped before draining callbacks" }
        check(latch.await(DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "Timed out draining FrameMetrics callbacks"
        }
    }

    @Suppress("DEPRECATION")
    private fun displayRefreshRateHz(activity: Activity): Float {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display ?: activity.windowManager.defaultDisplay
        } else {
            activity.windowManager.defaultDisplay
        }
        return display?.refreshRate ?: 0f
    }

    private fun captureArtStats(): ArtSnapshot = ArtSnapshot(
        gcCount = runtimeStat("art.gc.gc-count"),
        gcTimeMs = runtimeStat("art.gc.gc-time"),
        blockingGcCount = runtimeStat("art.gc.blocking-gc-count"),
        blockingGcTimeMs = runtimeStat("art.gc.blocking-gc-time"),
        bytesAllocated = runtimeStat("art.gc.bytes-allocated"),
        bytesFreed = runtimeStat("art.gc.bytes-freed"),
    )

    private fun runtimeStat(name: String): Long? = Debug.getRuntimeStat(name)?.toLongOrNull()

    private companion object {
        const val EXPECTED_PACKAGE = "app.auloud.player.readerbench"
        const val SETTLE_AFTER_LAUNCH_MS = 300L
        const val SETTLE_BETWEEN_PHASES_MS = 200L
        const val POLL_INTERVAL_MS = 25L
        const val PSS_SAMPLE_INTERVAL_MS = 100L
        const val PHASE_TIMEOUT_MS = 30_000L
        const val DRAIN_TIMEOUT_SECONDS = 5L

        fun deltaOrNull(before: Long?, after: Long?): Any =
            if (before != null && after != null) after - before else JSONObject.NULL

        fun percentileNs(sorted: List<Long>, percentile: Double): Long {
            val index = ceil(percentile * sorted.size).toInt().coerceIn(1, sorted.size) - 1
            return sorted[index]
        }
    }
}
