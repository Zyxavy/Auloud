package app.auloud.player.tts

import android.content.Context
import app.auloud.player.BuildConfig
import app.auloud.player.render.DebugRenderEngines
import java.io.File

/**
 * One engine graph for a host (book view, panel, voice lab, render service).
 * Holds the registry plus the native engines [release] must free. The
 * system driver is handed back for hosts that own its lifetime (the render
 * service); the screens leave it alone, as before.
 */
class EngineGraph internal constructor(
    val registry: EngineRegistry,
    val driver: AndroidSystemTtsDriver,
    val sherpa: SherpaPiperEngine?,
    val kitten: SherpaKittenEngine?
) {
    /** Frees the Piper and Kitten engines; callers run it off the main thread. */
    fun release() {
        sherpa?.release()
        kitten?.release()
    }
}

/**
 * Builds the registry the hosts share: the System tier always, sherpa Piper
 * and Kitten when a complete pack is present (constructors never load
 * models), and the beep engine in debug builds only. [scratchDir] is the
 * System adapter's scratch folder.
 */
fun buildEngineRegistry(context: Context, scratchDir: File): EngineGraph {
    val driver = AndroidSystemTtsDriver(context)
    return try {
        val adapter = SystemTtsAdapter(driver, scratchDir)
        val packs = scanAppModelPacks(context)
        val sherpa = packs.piperEngineOrNull()
        val kitten = packs.kittenEngineOrNull()
        val registry = EngineRegistry(
            listOfNotNull(
                adapter,
                sherpa,
                kitten,
                DebugRenderEngines.beepEngineIfDebug(BuildConfig.DEBUG)
            )
        )
        EngineGraph(registry, driver, sherpa, kitten)
    } catch (e: Exception) {
        runCatching { driver.shutdown() }
        throw e
    }
}
