package app.auloud.player

import android.app.Instrumentation
import android.content.ComponentName
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.PlaybackService
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Test

internal fun checkP15Tablet(packageName: String) {
    check(packageName == "app.auloud.player.packbench") { "Unexpected package $packageName" }
    check(Build.MODEL in setOf("SM-T500", "SM-T560NU")) { "Unsupported tablet ${Build.MODEL}" }
}

@UnstableApi
class P15ScreenTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private val power = checkNotNull(context.getSystemService(PowerManager::class.java))

    private fun <T> onMain(block: () -> T): T {
        val task = FutureTask<T> { block() }
        runner.runOnMainSync(task)
        return task.get()
    }

    private fun await(description: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!ready()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out waiting for $description" }
            SystemClock.sleep(100)
        }
    }

    private fun screen(on: Boolean) {
        val key = if (on) "KEYCODE_WAKEUP" else "KEYCODE_SLEEP"
        val output = runner.uiAutomation.executeShellCommand("input keyevent $key")
        ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
        await(key) { power.isInteractive == on }
    }

    @Test
    fun playbackWhileAsleep() {
        checkP15Tablet(context.packageName)
        val files = listOf("chapter.mp3", "chapter.ogg").map { File(context.filesDir, "p15/$it") }
        files.forEach { check(it.isFile) { "Missing $it" } }
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = onMain { MediaController.Builder(context, token).buildAsync() }
        val player = try {
            future.get(15, TimeUnit.SECONDS)
        } catch (error: Exception) {
            onMain { MediaController.releaseFuture(future) }
            throw error
        }
        try {
            for (pair in 1..5) {
                for (file in if (pair % 2 == 1) files else files.reversed()) {
                    val item = MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId(file.name).build()
                    onMain {
                        player.setMediaItem(item)
                        player.prepare()
                        player.play()
                    }
                    await(file.name) {
                        onMain {
                            player.currentMediaItem?.mediaId == file.name && player.isPlaying &&
                                player.currentPosition >= 500
                        }
                    }
                    val startMs: Long
                    val endMs: Long
                    val elapsedMs: Long
                    try {
                        screen(false)
                        val start = SystemClock.elapsedRealtime()
                        startMs = onMain { player.currentPosition }
                        repeat(10) {
                            SystemClock.sleep(1000)
                            check(!power.isInteractive && onMain { player.isPlaying }) {
                                "Screen woke or playback stopped during ${file.name}, pair $pair"
                            }
                        }
                        endMs = onMain { player.currentPosition }
                        elapsedMs = SystemClock.elapsedRealtime() - start
                    } finally {
                        screen(true)
                    }
                    val wakeMs = onMain {
                        check(player.isPlaying)
                        player.currentPosition
                    }
                    val pass = abs(endMs - startMs - elapsedMs) <= 500 && wakeMs >= endMs
                    val row = JSONObject().put("pair", pair).put("file", file.name)
                        .put("offStartMs", startMs).put("offEndMs", endMs)
                        .put("elapsedMs", elapsedMs).put("wakePositionMs", wakeMs).put("pass", pass)
                    runner.sendStatus(0, Bundle().apply {
                        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nP15_SCREEN $row\n")
                    })
                    check(pass) { row.toString() }
                }
            }
        } finally {
            onMain {
                try {
                    player.stop()
                } finally {
                    player.release()
                }
            }
        }
    }
}
