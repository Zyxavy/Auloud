package app.auloud.player.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamGapLockTest {

    private val log = mutableListOf<String>()
    private val gap = StreamGapLock({ log += "acquire:$it" }, { log += "release" })

    @Test
    fun beginAcquiresOnceWithATimeout() {
        gap.begin()
        gap.begin()
        assertEquals(listOf("acquire:${StreamGapLock.TIMEOUT_MS}"), log)
    }

    @Test
    fun endReleasesOnlyWhenHeld() {
        gap.end()
        assertEquals(emptyList<String>(), log)
        gap.begin()
        gap.end()
        gap.end()
        assertEquals(listOf("acquire:${StreamGapLock.TIMEOUT_MS}", "release"), log)
    }
}
