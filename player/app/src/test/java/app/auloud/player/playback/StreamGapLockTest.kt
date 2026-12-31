package app.auloud.player.playback

import android.util.Log
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

internal fun fakeGapLock(events: MutableList<String> = mutableListOf()): StreamGapLock {
    var held = false
    return StreamGapLock(
        acquire = { held = true; events += "gap-acquire" },
        release = { held = false; events += "gap-release" },
        isHeld = { held },
    )
}

class StreamGapLockTest {

    private val log = mutableListOf<String>()
    private var held = false
    private val gap = StreamGapLock({ held = true; log += "acquire:$it" }, { held = false; log += "release" }, { held })

    @Test
    fun retriesAfterAcquireFailureAndPlatformExpiry() {
        mockkStatic(Log::class)
        try {
            every { Log.w(any<String>(), any<String>()) } returns 0
            var attempts = 0
            var releases = 0
            val lock = StreamGapLock(
                acquire = { check(++attempts > 1); held = true },
                release = { check(++releases > 1); held = false },
                isHeld = { held },
            )
            lock.begin()
            lock.begin()
            held = false
            lock.begin()
            lock.end()
            lock.end()
            assertEquals(3, attempts)
            assertEquals(false, held)
            verify(exactly = 2) { Log.w(any<String>(), any<String>()) }
        } finally {
            unmockkStatic(Log::class)
        }
    }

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
