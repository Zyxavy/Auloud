package app.auloud.player.reader

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.library.PrefsLibraryFavoritesStore
import app.auloud.player.ui.theme.readerColors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import org.junit.Test

class ReaderInteractionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun originalEpubHighlightsAcrossSectionsAndClearsWhenStopped() {
        assumeTrue(Build.VERSION.SDK_INT >= 26)
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("epubTrial", true)
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.showWord(1) }
            var y = -1
            for (sid in 1..3) {
                scenario.onActivity { it.showWord(sid) }
                val previous = y
                await {
                    y = epubTintRow(activity)
                    y > previous + 15
                }
            }
            scenario.onActivity { it.showWord(0) }
            await { epubTintRow(activity) == -1 }
        }
    }

    // Read actual WebView pixels. The surrounding Compose toolbar also renders on a failed load.
    @androidx.annotation.RequiresApi(26)
    private fun epubTintRow(activity: ReaderTrialActivity): Int {
        val view = activity.window.decorView
        if (view.width == 0 || view.height == 0) return -1
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            val latch = CountDownLatch(1)
            var result = -1
            PixelCopy.request(activity.window, bitmap, { result = it; latch.countDown() }, Handler(Looper.getMainLooper()))
            check(latch.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
            val pixels = IntArray(bitmap.width)
            for (y in 0 until bitmap.height step 3) {
                bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
                if (pixels.count { it == 0xffffe082.toInt() } > 16) return y
            }
            return -1
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun libraryActionsTargetTheSameDeviceBook() {
        val favorites = PrefsLibraryFavoritesStore.fromContext(instrumentation.targetContext)
        favorites.setFavorite("harbor", false)
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("libraryTrial", true)
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it }
            for ((label, action) in listOf("Read" to "Read", "Listen" to "Listen", "Generate audiobook" to "generate")) {
                click("More options for Harbor")
                click(label)
                await { activity.libraryAction == "$action:harbor" }
            }
            click("Add Harbor to favorites")
            await { favorites.isFavorite("harbor") }
            scenario.recreate()
            click("Library options")
            click("Favorites")
            click("Remove Harbor from favorites")
            await { !favorites.isFavorite("harbor") }
            click("Show all books")
            click("More options for Harbor")
            click("Read")
        }
    }

    @Test
    fun hamburgerRestoresCollapsedLibrarySidebar() {
        val context = instrumentation.targetContext
        assumeTrue(context.resources.configuration.screenWidthDp >= 600)
        val prefs = app.auloud.player.settings.PrefsNavStore.fromContext(context)
        val previous = prefs.railCollapsed()
        try {
            prefs.setRailCollapsed(true)
            val intent = Intent(context, ReaderTrialActivity::class.java).putExtra("libraryTrial", true)
            ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
                click("Open menu")
                click("Settings")
                scenario.onActivity { check(it.libraryAction == "settings") }
                click("Hide navigation")
                await { prefs.railCollapsed() }
                scenario.recreate()
                click("Open menu")
                await { !prefs.railCollapsed() }
                click("Hide navigation")
            }
        } finally {
            prefs.setRailCollapsed(previous)
        }
    }

    @Test
    fun shelfOpensDetailsAndReadsTheSelectedDocument() {
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("libraryTrial", true)
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it }
            captureFixture(activity, "shelf")
            click("Harbor")
            captureFixture(activity, "details")
            click("READ")
            await { activity.libraryAction == "detail-read:harbor" }
        }
    }

    @Test
    fun darkShelfFiltersByAuthor() {
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("libraryTrial", true)
            .putExtra("darkShelf", true)
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it }
            captureFixture(activity, "dark-shelf")
            click("Search books")
            // The hint sits behind the editable field and can be omitted from the accessibility tree.
            setDialogText("Close search", "ada")
            fun visible(node: AccessibilityNodeInfo, label: String): Boolean =
                node.text?.toString() == label ||
                    (0 until node.childCount).any { node.getChild(it)?.let { visible(it, label) } == true }
            await {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
                visible(root, "Garden notebook") && !visible(root, "Harbor")
            }
            click("Close search")
            await {
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
                visible(root, "Harbor") && visible(root, "Garden notebook")
            }
            instrumentation.waitForIdleSync()
        }
    }

    @Test
    fun readerSettingsAndImmersiveModeKeepThePage() {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.manualPage(7) }
            await { activity.lastPage == 7 }
            captureFixture(activity, "page")
            click("Reading settings")
            click("Color mode    Day")
            click("Sepia")
            click("More options")
            click("Hide controls")
            click("PDF page 7")
            click("Reading settings")
            click("Color mode    Sepia")
            click("Day")
            click("Next page")
            await { activity.lastPage == 8 }
        }
    }

    // Opt-in, app-window-only evidence from generated fixtures in this isolated build.
    private fun captureFixture(activity: ReaderTrialActivity, name: String) {
        if (Build.VERSION.SDK_INT < 26 || InstrumentationRegistry.getArguments().getString("capture") != "true") return
        instrumentation.waitForIdleSync()
        SystemClock.sleep(900)
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            val latch = CountDownLatch(1)
            var result = -1
            PixelCopy.request(activity.window, bitmap, { result = it; latch.countDown() }, Handler(Looper.getMainLooper()))
            check(latch.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
            java.io.File(requireNotNull(activity.externalCacheDir), "$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun highlightZoomRotateAndNavigate() {
        assumeTrue(Build.VERSION.SDK_INT >= 26)
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it }
            fun rotate(landscape: Boolean) {
                scenario.onActivity {
                    it.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                await { (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) == landscape }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(500)
            }
            rotate(false)
            val first = highlightX(activity)
            scenario.onActivity { it.showWord(3) }
            SystemClock.sleep(300)
            val next = highlightX(activity)
            check(next > first) { "Highlight did not move ($first to $next)" }

            scenario.onActivity { it.manualPage(7) }
            await { activity.lastPage == 7 }
            val portrait = activity.pixelWidth
            click("Reading settings")
            click("Zoom in")
            SystemClock.sleep(500)
            val zoom = activity.pixelWidth
            check(zoom >= portrait)
            click("Reading settings")
            click("Zoom out")
            await { activity.pixelWidth == portrait }
            rotate(true)
            await { activity.lastPage == 7 && activity.pixelWidth >= portrait }
            val landscape = activity.pixelWidth
            click("Next page")
            await { activity.lastPage == 8 }
            click("Previous page")
            await { activity.lastPage == 7 }
            check(activity.fidelity)
            report("portrait=$portrait zoom=$zoom landscape=$landscape highlight=$first,$next")
        }
    }

    @Test
    fun jumpToGiantPageAfterMixedSizes() {
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("mixedPages", true)
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.manualPage(1) }
            await { activity.lastPage == 1 }
            for (number in listOf(899, 903, 8, 901, 900)) {
                scenario.onActivity { it.manualPage(number) }
                SystemClock.sleep(20)
            }
            await { activity.lastPage == 900 }
            repeat(2) {
                click("Reading settings")
                click("Zoom in")
                instrumentation.waitForIdleSync()
                click("Reading settings")
                click("Zoom out")
                instrumentation.waitForIdleSync()
            }
            click("Previous page")
            await { activity.lastPage == 899 && activity.pixelWidth > activity.pixelHeight }
            click("Next page")
            await { activity.lastPage == 900 && activity.pixelHeight > activity.pixelWidth }
            check(activity.fidelity && activity.pixelHeight <= 1200)
        }
    }

    @Test
    fun highlightAndNoteSurviveRecreationAndCanBeRemoved() {
        val context = instrumentation.targetContext
        val id = "preview:" + java.util.UUID.randomUUID()
        val store = PdfMarksStore(context.getSharedPreferences(PDF_MARKS_PREFS, 0))
        val intent = Intent(context, ReaderTrialActivity::class.java).putExtra("markSession", id)
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.manualPage(7) }
            await { activity.lastPage == 7 }
            instrumentation.waitForIdleSync()
            pressThirdLine(7)
            click("Highlight or note")
            click("Green")
            setDialogText("Save highlight", "Check this passage")
            click("Save")
            await { store.load(id).singleOrNull()?.let {
                it.page == 7 && it.color == PdfMarkColor.GREEN && it.note == "Check this passage"
            } == true }
            scenario.recreate()
            scenario.onActivity { activity = it; it.manualPage(7) }
            await { activity.lastPage == 7 }
            click("Contents and marks")
            click("Quotes")
            click("Edit")
            setDialogText("Edit highlight", "Checked")
            click("Save")
            await { store.load(id).singleOrNull()?.note == "Checked" }
            click("Contents and marks")
            click("Quotes")
            click("Remove")
            await { store.load(id).isEmpty() }
        }
    }

    @Test
    fun searchJumpsToMatchAndReturnsToOriginalPage() {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.manualPage(7) }
            await { activity.lastPage == 7 }
            click("Search PDF")
            setDialogText("Word or phrase", "Harbor log 9.")
            click("Go to page 9")
            await { activity.lastPage == 9 }
            click("Back to page 7")
            await { activity.lastPage == 7 }
        }
    }

    private fun setDialogText(label: String, value: String) {
        fun containsLabel(node: AccessibilityNodeInfo): Boolean =
            node.text?.contains(label) == true || node.contentDescription?.contains(label) == true ||
                (0 until node.childCount).any { node.getChild(it)?.let(::containsLabel) == true }
        fun edit(node: AccessibilityNodeInfo): Boolean {
            if (node.isEditable) return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })
            return (0 until node.childCount).any { node.getChild(it)?.let(::edit) == true }
        }
        await {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@await false
            root.packageName == "app.auloud.player.readerbench" && containsLabel(root) && edit(root)
        }
    }

    @Test
    fun longPressRepeatedLineSelectsTextWithoutNavigating() {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.manualPage(7) }
            await { activity.lastPage == 7 }
            instrumentation.waitForIdleSync()
            pressThirdLine(7)
            click("Select sentence")
            click("Close selection")
            check(activity.lastPage == 7)
        }
    }

    @Test
    fun browseCanReturnToSpeechOrRestartOnVisiblePage() {
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("speechPreview", true)
            .putExtra("previewSession", java.util.UUID.randomUUID().toString())
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it }
            await { activity.lastPage == 24 }
            click("Read from here")
            val monitor = app.auloud.player.playback.PdfSpeechBridge.state
            await { monitor.value?.speaking?.page == 24 }
            click("Previous page")
            await { activity.lastPage == 23 }
            click("Back to now")
            await { activity.lastPage == 24 }
            click("Previous page")
            await { activity.lastPage == 23 }
            click("Stream from here")
            await { monitor.value?.speaking?.page == 23 }
            check(activity.lastPage == 23)
            await { monitor.value?.speaking?.page == 24 }
            await { monitor.value == null }
        }
    }

    @Test
    fun selectedPreviewStartsOnThirdOccurrenceWithoutImport() {
        val intent = Intent(instrumentation.targetContext, ReaderTrialActivity::class.java)
            .putExtra("speechPreview", true)
            .putExtra("previewSession", java.util.UUID.randomUUID().toString())
        ActivityScenario.launch<ReaderTrialActivity>(intent).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it }
            await { activity.lastPage == 24 }
            instrumentation.waitForIdleSync()
            pressThirdLine(24)
            click("Start TTS here")
            val monitor = app.auloud.player.playback.PdfSpeechBridge.state
            await { monitor.value?.speaking != null || monitor.value?.error != null }
            val first = checkNotNull(monitor.value?.speaking) { "Preview failed: ${monitor.value?.error}" }
            val starts = Regex("Harbor").findAll(first.text).map { it.range.first }.toList()
            check(first.page == 24 && starts.size == 3 && first.range.first == starts.last()) {
                "Expected the third occurrence, got $first"
            }
            if (Build.VERSION.SDK_INT >= 26) {
                await { monitor.value?.speaking != null && hasPdfSpeechTint(activity) }
            }
            await { monitor.value == null }
            val bridge = app.auloud.player.playback.PdfSpeechBridge
            val saved = checkNotNull(bridge.lastAudible.value)
            check(saved.page == 24 && saved.sid > first.sid)
            bridge.attachStore(null)
            check(bridge.lastAudible.value == null)
            scenario.recreate()
            await { bridge.lastAudible.value == saved }
            check(monitor.value == null)
            click("Resume listening")
            await { monitor.value?.speaking != null || monitor.value?.error != null }
            val resumed = checkNotNull(monitor.value?.speaking) { "Resume failed: ${monitor.value?.error}" }
            check(resumed.page == saved.page && resumed.sid == saved.sid)
            await { monitor.value == null }
        }
    }

    /** The self-made page has only black text and a violet block on white.
     * The amber overlay is the only source of these pixels during playback. */
    @androidx.annotation.RequiresApi(26)
    private fun hasPdfSpeechTint(activity: ReaderTrialActivity): Boolean {
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var result = -1
        PixelCopy.request(activity.window, bitmap, { result = it; latch.countDown() }, Handler(Looper.getMainLooper()))
        check(latch.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
        try {
            val row = IntArray(bitmap.width)
            for (y in 0 until bitmap.height step 2) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                if (row.count { pixel ->
                        android.graphics.Color.red(pixel) in 240..249 &&
                            android.graphics.Color.green(pixel) in 211..227 &&
                            android.graphics.Color.blue(pixel) in 157..185
                    } >= 8) return true
            }
            return false
        } finally {
            bitmap.recycle()
        }
    }

    private fun pressThirdLine(page: Int) {
        val bounds = android.graphics.Rect()
        fun find(node: AccessibilityNodeInfo): Boolean {
            if (node.contentDescription?.toString() == "PDF page $page") {
                node.getBoundsInScreen(bounds)
                return true
            }
            return (0 until node.childCount).any { node.getChild(it)?.let(::find) == true }
        }
        await { instrumentation.uiAutomation.rootInActiveWindow?.let(::find) == true }
        // The third Harbor starts at (40,80) on a 612 point wide sheet.
        val scale = bounds.width() / 612f
        val down = SystemClock.uptimeMillis()
        fun send(action: Int) {
            val event = android.view.MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), action,
                bounds.left + 54 * scale, bounds.top + 76 * scale, 0
            )
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
        send(android.view.MotionEvent.ACTION_DOWN)
        val hold = android.view.ViewConfiguration.getLongPressTimeout()
        SystemClock.sleep(if (hold <= 500) 380L else hold + 100L)
        send(android.view.MotionEvent.ACTION_UP)
    }

    @Test
    fun stoppedReaderDefersPageChangeUntilVisible() {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity { activity = it; it.manualPage(3) }
            await { activity.lastPage == 3 }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            val before = activity.frameCount
            instrumentation.runOnMainSync { activity.manualPage(19) }
            instrumentation.waitForIdleSync()
            SystemClock.sleep(500)
            check(activity.lastPage == 3 && activity.frameCount == before)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            await { activity.lastPage == 19 }
            check(activity.fidelity)
        }
    }

    @Test
    fun rapidNavigationEndsOnRequestedPage() {
        ActivityScenario.launch(ReaderTrialActivity::class.java).use { scenario ->
            lateinit var activity: ReaderTrialActivity
            scenario.onActivity {
                activity = it
                it.startPdf()
            }
            await { activity.pdfDone }
            check(activity.lastPage == 2 && activity.fidelity && activity.frameCount >= 10)
            report("pages=${activity.frameCount} bytes=${activity.renderedBytes} width=${activity.pixelWidth} height=${activity.pixelHeight}")
        }
    }

    private fun report(message: String) = instrumentation.sendStatus(0, Bundle().apply {
        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nP7_VIEW $message\n")
    })

    private fun click(label: String) {
        val automation = instrumentation.uiAutomation
        fun find(node: AccessibilityNodeInfo, button: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            val parent = if (node.isClickable) node else button
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return parent
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                find(child, parent)?.let { return it }
            }
            return null
        }
        // Compose omits fully clipped controls from the accessibility tree.
        // The 360 dp test window only exposes part of the horizontal toolbar.
        val selection = label == "Select sentence" || label == "Close selection"
        val forward = label in listOf("Zoom out", "Saved marks", "Search PDF", "Select sentence")
        fun scrollToolbar(node: AccessibilityNodeInfo): Boolean {
            if (node.isScrollable && node.actionList.any {
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id ||
                        it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                }) {
                fun isSelectionRow(item: AccessibilityNodeInfo): Boolean =
                    item.text?.toString() in listOf("Close selection", "Copy", "Highlight or note", "Select sentence") ||
                        (0 until item.childCount).any { item.getChild(it)?.let(::isSelectionRow) == true }
                if (selection && !isSelectionRow(node)) return false
                // A whole viewport scroll can skip a button straddling the edge.
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                if (rect.isEmpty) return false
                val down = SystemClock.uptimeMillis()
                for (step in 0..10) {
                    val action = when (step) {
                        0 -> android.view.MotionEvent.ACTION_DOWN
                        10 -> android.view.MotionEvent.ACTION_UP
                        else -> android.view.MotionEvent.ACTION_MOVE
                    }
                    val dx = (5 - step.coerceAtMost(9)) * rect.width() * .045f
                    val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        rect.exactCenterX() + (if (forward) dx else -dx), rect.exactCenterY(), 0)
                    try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                    SystemClock.sleep(if (step == 9) 140 else 20)
                }
                return true
            }
            return (0 until node.childCount).any { node.getChild(it)?.let(::scrollToolbar) == true }
        }
        await {
            val root = automation.rootInActiveWindow ?: return@await false
            if (root.packageName != "app.auloud.player.readerbench") return@await false
            val button = find(root, null)
            if (button != null) return@await button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if ((forward || selection || label in listOf("Zoom in", "Previous page", "Next page")) && scrollToolbar(root)) {
                instrumentation.waitForIdleSync()
            }
            false
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < end) { "Timed out waiting for reader" }
            SystemClock.sleep(50)
        }
    }

    @androidx.annotation.RequiresApi(26)
    private fun highlightX(activity: ReaderTrialActivity): Int {
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var result = -1
        PixelCopy.request(activity.window, bitmap, { result = it; latch.countDown() }, Handler(Looper.getMainLooper()))
        check(latch.await(3, TimeUnit.SECONDS) && result == PixelCopy.SUCCESS)
        val color = readerColors(dark = false, sepia = false).highlight.toArgb()
        val pixels = IntArray(bitmap.width)
        var left = bitmap.width
        for (y in 0 until bitmap.height / 2) {
            bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
            val x = pixels.indexOf(color)
            if (x >= 0) left = minOf(left, x)
        }
        check(left < bitmap.width) { "No highlight pixels" }
        bitmap.recycle()
        return left
    }
}
