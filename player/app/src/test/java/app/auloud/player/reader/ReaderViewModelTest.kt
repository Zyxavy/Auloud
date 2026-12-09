package app.auloud.player.reader

import android.net.Uri
import app.auloud.player.playback.PlaybackState
import app.auloud.player.storage.BundleStorage
import app.cash.turbine.test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RA3: [ReaderViewModel] against a fake playback flow and map-backed
 * storage (plain JVM; the ~200 ms ticker runs at 25 ms here).
 */
class ReaderViewModelTest {

    private class FakeStorage(private val files: Map<String, String>) : BundleStorage {
        override fun listBundleDirs(root: String): List<String> = emptyList()
        override fun readText(path: String): String =
            files[path] ?: throw java.io.IOException("missing: $path")
        override fun exists(path: String): Boolean = files.containsKey(path)
        override fun audioUri(bundleDir: String, relPath: String): Uri =
            throw UnsupportedOperationException("not used by the reader")
        override fun coverUri(bundleDirPath: String, coverRel: String): String? = null
    }

    private fun chapterPayload(title: String, secondStart: Long = 1500L): String {
        return """{"spec_version": "1.0", "chapter": 1, "title": "$title",
            "duration_ms": 3000,
            "blocks": [{"id": 1, "type": "para", "sentences": [
            {"sid": 1, "speaker": "narrator", "start_ms": 0, "end_ms": 1000, "text": "One. "},
            {"sid": 2, "speaker": "narrator", "start_ms": $secondStart, "end_ms": 2500, "text": "Two. "},
            {"sid": 3, "speaker": "narrator", "start_ms": 2600, "end_ms": 2900, "text": "Three. "}]}]}"""
    }

    private fun viewModel(
        playback: MutableStateFlow<PlaybackState>,
        files: Map<String, String>,
        pathFor: (Int) -> String? = { "text/ch001.json" },
        onSeekTo: (Long) -> Unit = {},
        onPlay: () -> Unit = {},
        debounceMs: Long = 25L
    ): ReaderViewModel {
        return ReaderViewModel(
            playback = playback,
            storage = FakeStorage(files),
            textPathForChapter = pathFor,
            dispatcher = Dispatchers.Unconfined,
            tickerMs = 25L,
            onSeekTo = onSeekTo,
            onPlay = onPlay,
            debounceMs = debounceMs
        )
    }

    /** Collects state with turbine, always clearing the ticker afterwards. */
    private suspend fun ReaderViewModel.collectTest(
        block: suspend app.cash.turbine.ReceiveTurbine<ReaderState>.() -> Unit
    ) {
        try {
            state.test(validate = block)
        } finally {
            clear()
        }
    }

    private fun playback(chapterIndex: Int = 0, positionMs: Long = 100L): MutableStateFlow<PlaybackState> {
        return MutableStateFlow(PlaybackState(isPlaying = true, chapterIndex = chapterIndex, positionMs = positionMs))
    }

    @Test
    fun initialLoad_emitsLoadingThenChapterWithSid() = runBlocking {
        val vm = viewModel(playback(), mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null && state.textError == null) state = awaitItem()
            assertEquals("Ch 1", state.chapter?.title)
            assertEquals(1, state.currentSid)
            assertEquals(100L, state.positionMs)
            assertTrue(state.isPlaying)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun tickStaysSilentWhileSidUnchanged() = runBlocking {
        val vm = viewModel(playback(positionMs = 100L), mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
                var state = awaitItem()
                while (state.chapter == null) state = awaitItem()
                // Several 25 ms ticks pass with the highlight on sid 1: nothing new.
                delay(100L)
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun positionAdvance_movesHighlight() = runBlocking {
        val flow = playback(positionMs = 100L)
        val vm = viewModel(flow, mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            assertEquals(1, state.currentSid)
            flow.value = flow.value.copy(positionMs = 1600L)
            state = awaitItem()
            while (state.currentSid != 2) state = awaitItem()
            assertEquals(2, state.currentSid)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun highlightChange_recordsLagAverageAndMax() = runBlocking {
        val flow = playback(positionMs = 100L)
        val vm = viewModel(flow, mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            // Fresh load: no change yet, no samples.
            assertEquals(null, state.lagAvgMs)
            assertEquals(null, state.lagMaxMs)
            // 1700 -> sid 2 (start 1500): lag 200.
            flow.value = flow.value.copy(positionMs = 1700L)
            state = awaitItem()
            while (state.currentSid != 2) state = awaitItem()
            assertEquals(200L, state.lagAvgMs)
            assertEquals(200L, state.lagMaxMs)
            // 2700 -> sid 3 (start 2600): lag 100; avg 150, max 200.
            flow.value = flow.value.copy(positionMs = 2700L)
            state = awaitItem()
            while (state.currentSid != 3) state = awaitItem()
            assertEquals(150L, state.lagAvgMs)
            assertEquals(200L, state.lagMaxMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun chapterChange_resetsLag() = runBlocking {
        val files = mapOf(
            "text/ch001.json" to chapterPayload("Ch 1"),
            "text/ch002.json" to chapterPayload("Ch 2")
        )
        val flow = playback(chapterIndex = 0, positionMs = 100L)
        val vm = viewModel(flow, files, pathFor = { "text/ch00${it + 1}.json" })
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            // One recorded change before the chapter flips.
            flow.value = flow.value.copy(positionMs = 1700L)
            state = awaitItem()
            while (state.currentSid != 2) state = awaitItem()
            assertEquals(200L, state.lagAvgMs)
            flow.value = flow.value.copy(chapterIndex = 1, positionMs = 100L)
            state = awaitItem()
            while (state.chapter?.title != "Ch 2") state = awaitItem()
            assertEquals(null, state.lagAvgMs)
            assertEquals(null, state.lagMaxMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun chapterChange_reloadsTextAndResetsFollow() = runBlocking {
        val files = mapOf(
            "text/ch001.json" to chapterPayload("Ch 1"),
            "text/ch002.json" to chapterPayload("Ch 2")
        )
        val flow = playback(chapterIndex = 0)
        val vm = viewModel(flow, files, pathFor = { "text/ch00${it + 1}.json" })
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            assertEquals("Ch 1", state.chapter?.title)
            vm.onUserScrolled()
            assertEquals(FollowState.Detached, awaitItem().follow)
            flow.value = flow.value.copy(chapterIndex = 1, positionMs = 100L)
            state = awaitItem()
            while (state.chapter?.title != "Ch 2") state = awaitItem()
            assertEquals(FollowState.Following, state.follow)
            assertEquals(1, state.currentSid)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun loadFailure_setsErrorAndKeepsControlsUsable() = runBlocking {
        val vm = viewModel(playback(), emptyMap())
        vm.collectTest {
            var state = awaitItem()
            while (state.textError == null) state = awaitItem()
            assertNull(state.chapter)
            assertNull(state.currentSid)
            assertEquals(TextKind.Missing, state.textKind)
            assertTrue(state.textError?.contains("ch001") == true)
            vm.setMode(ReaderMode.Read)
            assertEquals(ReaderMode.Read, awaitItem().mode)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun loadFailurePdf_reportsPdfForm() = runBlocking {
        val payload = """{"spec_version": "1.0", "chapter": 1, "title": "P",
            "duration_ms": 1000, "pages": [{"page": 1, "start_ms": 0}]}"""
        val vm = viewModel(playback(), mapOf("text/ch001.json" to payload))
        vm.collectTest {
            var state = awaitItem()
            while (state.textError == null) state = awaitItem()
            assertEquals(TextKind.PdfForm, state.textKind)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun loadFailureCorrupt_reportsCorrupt() = runBlocking {
        val vm = viewModel(playback(), mapOf("text/ch001.json" to "{ not json"))
        vm.collectTest {
            var state = awaitItem()
            while (state.textError == null) state = awaitItem()
            assertEquals(TextKind.Corrupt, state.textKind)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun headingOnlyChapter_loadsWithNullHighlight() = runBlocking {
        val payload = """{"spec_version": "1.0", "chapter": 1, "title": "Part One",
            "duration_ms": 800,
            "blocks": [{"id": 1, "type": "heading", "level": 1,
            "sentences": [{"sid": 1, "speaker": "narrator",
            "start_ms": 0, "end_ms": 800, "text": "Part One "}]}]}"""
        val vm = viewModel(playback(), mapOf("text/ch001.json" to payload))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null && state.textError == null) state = awaitItem()
            assertEquals("Part One", state.chapter?.title)
            assertEquals(1, state.currentSid)
            assertEquals(null, state.textKind)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun scrollAndBackToNow_flipFollow() = runBlocking {
        val vm = viewModel(playback(), mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            assertEquals(FollowState.Following, state.follow)
            vm.onUserScrolled()
            assertEquals(FollowState.Detached, awaitItem().follow)
            vm.onBackToNow()
            assertEquals(FollowState.Following, awaitItem().follow)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setMode_preservesPlace() = runBlocking {
        val vm = viewModel(playback(positionMs = 1600L), mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            assertNotNull(state.chapter)
            val sid = state.currentSid
            val pos = state.positionMs
            vm.setMode(ReaderMode.Read)
            state = awaitItem()
            assertEquals(ReaderMode.Read, state.mode)
            assertEquals(sid, state.currentSid)
            assertEquals(pos, state.positionMs)
            assertNotNull(state.chapter)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun sentenceTap_armsPromptWithoutSeeking() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) }
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.onUserScrolled()
            assertEquals(FollowState.Detached, awaitItem().follow)
            vm.onSentenceTap(2)
            assertTrue(sought.isEmpty())
            state = awaitItem()
            assertEquals(2, state.pendingTapSid)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun confirmTapJump_seeksToStartAndReattaches() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) }
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.onUserScrolled()
            assertEquals(FollowState.Detached, awaitItem().follow)
            vm.onSentenceTap(2)
            assertEquals(2, awaitItem().pendingTapSid)
            vm.confirmTapJump()
            assertEquals(listOf(1500L), sought)
            state = awaitItem()
            assertNull(state.pendingTapSid)
            assertEquals(FollowState.Following, state.follow)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun confirmTapJump_closesPromptBeforeSeekAndStartsPlayback() = runBlocking {
        lateinit var vm: ReaderViewModel
        var armedDuringSeek: Int? = -1
        var played = false
        vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { armedDuringSeek = vm.state.value.pendingTapSid },
            onPlay = { played = true }
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.onSentenceTap(2)
            assertEquals(2, awaitItem().pendingTapSid)
            vm.confirmTapJump()
            assertNull(armedDuringSeek)
            assertTrue(played)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun dismissTapJump_closesPromptWithoutSeeking() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) }
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.onSentenceTap(2)
            assertEquals(2, awaitItem().pendingTapSid)
            vm.dismissTapJump()
            assertNull(awaitItem().pendingTapSid)
            assertTrue(sought.isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun sentenceTap_unknownSid_ignored() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) }
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.onSentenceTap(99)
            assertTrue(sought.isEmpty())
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun setMode_everyTransition_preservesPlace() = runBlocking {
        val vm = viewModel(playback(positionMs = 1600L), mapOf("text/ch001.json" to chapterPayload("Ch 1")))
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            val sid = state.currentSid
            val pos = state.positionMs
            val chapter = state.chapter
            ReaderMode.entries.forEach { from ->
                vm.setMode(from)
                if (state.mode != from) state = awaitItem()
                ReaderMode.entries.forEach { to ->
                    vm.setMode(to)
                    if (state.mode != to) state = awaitItem()
                    assertEquals(to, state.mode)
                    assertEquals(sid, state.currentSid)
                    assertEquals(pos, state.positionMs)
                    assertEquals(chapter, state.chapter)
                }
            }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun topVisible_ignoredOutsideReadMode() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) }
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            // Default mode is ReadListen: scroll reports change nothing.
            vm.onTopVisibleSid(2)
            expectNoEvents()
            assertTrue(sought.isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun topVisible_inReadMode_settlesOnLastReport() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) },
            debounceMs = 100L
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.setMode(ReaderMode.Read)
            assertEquals(ReaderMode.Read, awaitItem().mode)
            // Settling is a detached (user scroll) behavior only.
            vm.onUserScrolled()
            assertEquals(FollowState.Detached, awaitItem().follow)
            // Rapid scrolls: only the last report settles.
            vm.onTopVisibleSid(1)
            vm.onTopVisibleSid(2)
            state = awaitItem()
            while (state.currentSid != 2) state = awaitItem()
            assertEquals(listOf(1500L), sought)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun topVisibleFromPreviousChapterCannotSeekReusedSid() = runBlocking {
        val sought = ArrayList<Long>()
        val flow = playback()
        val vm = viewModel(
            flow,
            mapOf("first" to chapterPayload("Ch 1"), "second" to chapterPayload("Ch 2")),
            pathFor = { if (it == 0) "first" else "second" },
            onSeekTo = { sought.add(it) },
            debounceMs = 200L
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.setMode(ReaderMode.Read)
            vm.onUserScrolled()
            vm.onTopVisibleSid(2)
            flow.value = flow.value.copy(chapterIndex = 1)
            while (state.chapter?.title != "Ch 2") state = awaitItem()
            vm.onUserScrolled()
            delay(250L)
            assertTrue(sought.isEmpty())
            assertEquals(1, vm.state.value.currentSid)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun topVisible_unknownSid_ignored() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) },
            debounceMs = 50L
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.setMode(ReaderMode.Read)
            assertEquals(ReaderMode.Read, awaitItem().mode)
            vm.onTopVisibleSid(99)
            // Outlast the 50 ms debounce: the settle must fire and do nothing.
            delay(150L)
            expectNoEvents()
            assertTrue(sought.isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun settle_doesNotOverrideTapJumpWithinDebounce() = runBlocking {
        val sought = ArrayList<Long>()
        val vm = viewModel(
            playback(positionMs = 100L),
            mapOf("text/ch001.json" to chapterPayload("Ch 1")),
            onSeekTo = { sought.add(it) },
            debounceMs = 100L
        )
        vm.collectTest {
            var state = awaitItem()
            while (state.chapter == null) state = awaitItem()
            vm.setMode(ReaderMode.Read)
            assertEquals(ReaderMode.Read, awaitItem().mode)
            vm.onUserScrolled()
            assertEquals(FollowState.Detached, awaitItem().follow)
            vm.onTopVisibleSid(1)
            vm.onSentenceTap(2)
            assertEquals(2, awaitItem().pendingTapSid)
            vm.confirmTapJump()
            delay(250L)
            // Only the confirmed jump sought; the stale scroll report did not.
            assertEquals(listOf(1500L), sought)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
