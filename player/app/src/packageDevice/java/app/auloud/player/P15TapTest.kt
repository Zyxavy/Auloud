package app.auloud.player

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.playback.OpusRenderersFactory
import app.auloud.player.playback.PlaybackState
import app.auloud.player.reader.ReaderScreen
import app.auloud.player.reader.ReaderViewModel
import app.auloud.player.storage.BundleStorage
import app.auloud.player.storage.FileBundleStorage
import app.auloud.player.ui.theme.AuloudTheme
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test

@UnstableApi
class P15TapTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext
    private lateinit var reader: ReaderViewModel

    @Test
    fun tapOpusSentences() {
        check(context.packageName == "app.auloud.player.packbench" && Build.MODEL == "SM-T500")
        val directory = File(context.filesDir, "p15")
        check(File(directory, "chapter.ogg").isFile)
        val targets = listOf(
            "Opening sentence." to 0L,
            "Early sentence." to 60_000L,
            "Middle sentence." to 900_000L,
            "Late sentence." to 1_794_000L
        )
        val blocks = targets.mapIndexed { index, (text, start) ->
            """{"id":${index + 1},"type":"para","sentences":[{"sid":${index + 1},
                "speaker":"narrator","text":"$text","start_ms":$start,"end_ms":${start + 5000}}]}"""
        }
        val textPath = "text/ch001.json"
        val chapter = """{"spec_version":"1.3","chapter":1,
                "title":"P15","duration_ms":1800000,"blocks":[${blocks.joinToString()}]}"""
        val storage = object : BundleStorage by FileBundleStorage() {
            override fun exists(path: String) = path == textPath
            override fun sizeBytes(path: String) = chapter.toByteArray().size.toLong()
            override fun readText(path: String) = chapter
        }
        val playback = MutableStateFlow(PlaybackState(chapterCount = 1, durationMs = 1_800_000))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var player: ExoPlayer
            runner.runOnMainSync {
                player = ExoPlayer.Builder(context, OpusRenderersFactory(context)).build()
            }
            reader = ReaderViewModel(playback, storage, { textPath },
                onSeekTo = { player.seekTo(it) }, onPlay = { player.play() })
            try {
                await("opening sentence") { reader.state.value.currentSid == 1 }
                scenario.onActivity { activity ->
                    player.setMediaItem(MediaItem.fromUri(storage.audioUri(directory.path, "chapter.ogg")))
                    player.prepare()
                    activity.setContent {
                        AuloudTheme {
                            ReaderScreen(
                                state = reader.state.collectAsState().value,
                                onBack = {},
                                onSentenceTap = reader::onSentenceTap,
                                onConfirmTapJump = reader::confirmTapJump,
                                onDismissTapJump = reader::dismissTapJump
                            )
                        }
                    }
                }
                for (index in 1 until targets.size) {
                    val (label, start) = targets[index]
                    tap(label)
                    await("confirmation for $label") { reader.state.value.pendingTapSid == index + 1 }
                    tap("Jump")
                    await("playback and highlight for $label") {
                        runner.runOnMainSync {
                            playback.value = playback.value.copy(
                                isPlaying = player.isPlaying, positionMs = player.currentPosition
                            )
                        }
                        val snapshot = playback.value
                        reader.state.value.pendingTapSid == null &&
                            snapshot.isPlaying && snapshot.positionMs in (start + 100)..(start + 3000) &&
                            reader.state.value.currentSid == index + 1
                    }
                    Log.i("P15Tap", "targetMs=$start positionMs=${playback.value.positionMs} sid=${reader.state.value.currentSid}")
                    runner.runOnMainSync { player.pause() }
                }
            } finally {
                reader.clear()
                runner.runOnMainSync { player.release() }
            }
        }
    }

    private fun tap(label: String) {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && (node.text?.toString()?.trim() == label ||
                    node.contentDescription?.toString() == label)) return node
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                find(child)?.let { return it }
            }
            return null
        }
        val bounds = Rect()
        await(label) {
            val root = runner.uiAutomation.rootInActiveWindow ?: return@await false
            if (root.packageName?.toString() != context.packageName) return@await false
            val node = find(root) ?: return@await false
            node.getBoundsInScreen(bounds)
            !bounds.isEmpty
        }
        // Paragraph nodes span the reader width. Hit the first word.
        val x = if (label == "Jump") bounds.exactCenterX() else bounds.left + 24 * context.resources.displayMetrics.density
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, bounds.exactCenterY(), 0)
            runner.sendPointerSync(event)
            event.recycle()
        }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            val state = reader.state.value
            check(state.textError == null) { "P15 chapter load failed: ${state.textError}" }
            check(SystemClock.elapsedRealtime() < end) {
                val active = runner.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName
                "Timed out waiting for $description. packbenchActive=$active blocks=${state.chapter?.blocks?.size} " +
                    "sid=${state.currentSid} pending=${state.pendingTapSid} " +
                    "positionMs=${state.positionMs} playing=${state.isPlaying}"
            }
            SystemClock.sleep(50)
        }
    }
}
