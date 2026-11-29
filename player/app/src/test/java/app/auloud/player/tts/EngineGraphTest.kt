package app.auloud.player.tts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Engine graph lifecycle on plain JVM (fake System TTS driver, tmp scratch).
 *
 * The screens and the render service hold one graph each; releasing it must
 * shut the System TTS binding down, and a build that fails partway must not
 * leak the binding it already opened.
 */
class EngineGraphTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun release_shutsDriverDown_andIsSafeToRepeat() {
        val driver = FakeSystemTtsDriver()
        val graph = buildEngineRegistry(tmp.root, { driver }, { emptyList() }, debug = false)
        assertFalse(driver.shutDown)
        graph.release()
        assertTrue(driver.shutDown)
        graph.release()
    }

    @Test
    fun buildFailingPartway_shutsDriverDown_andRethrows() {
        val driver = FakeSystemTtsDriver()
        val boom = IllegalStateException("pack scan failed")
        var caught: Throwable? = null
        try {
            buildEngineRegistry(tmp.root, { driver }, { throw boom }, debug = false)
        } catch (e: Throwable) {
            caught = e
        }
        assertEquals(boom, caught)
        assertTrue(driver.shutDown)
    }

    @Test
    fun successfulBuild_leavesDriverRunning() {
        val driver = FakeSystemTtsDriver()
        buildEngineRegistry(tmp.root, { driver }, { emptyList() }, debug = false)
        assertFalse(driver.shutDown)
    }
}
