package app.auloud.player.tts

import android.content.Context
import app.auloud.player.BuildConfig
import app.auloud.player.render.DebugRenderEngines
import java.io.File

/**
 * One engine graph for a host (book view, panel, voice lab, render service).
 * [release] frees everything the graph owns: the native Piper and Kitten
 * engines and the System TTS binding behind the System tier.
 */
class EngineGraph internal constructor(
    val registry: EngineRegistry,
    val driver: SystemTtsDriver,
    val sherpa: SherpaPiperEngine?,
    val kitten: SherpaKittenEngine?
) {
    /**
     * Frees every engine and the System TTS binding. Callers run it off the
     * main thread (sherpa release waits for an in-flight generate). Safe to
     * repeat: each step is idempotent and a failing step does not skip the rest.
     */
    fun release() {
        quietly { sherpa?.release() }
        quietly { kitten?.release() }
        quietly { driver.shutdown() }
    }
}

/**
 * Builds the registry the hosts share: the System tier always, sherpa Piper
 * and Kitten when a complete pack is present (constructors never load
 * models), and the beep engine in debug builds only. [scratchDir] is the
 * System adapter's scratch folder.
 */
internal fun buildEngineRegistry(context: Context, scratchDir: File, speech: BookSpeech? = null): EngineGraph =
    buildEngineRegistry(
        scratchDir = scratchDir,
        driverFactory = { AndroidSystemTtsDriver(context) },
        packsOf = { scanAppModelPacks(context) },
        debug = BuildConfig.DEBUG,
        speech = speech
    )

/**
 * The builder with its Context-bound steps injected, so the failure path runs
 * on the JVM with a fake driver. If any step throws, the binding already opened
 * is shut down, any engine already built is released, and the error rethrows.
 */
internal fun buildEngineRegistry(
    scratchDir: File,
    driverFactory: () -> SystemTtsDriver,
    packsOf: () -> List<ModelPack>,
    debug: Boolean,
    speech: BookSpeech? = null,
): EngineGraph {
    val driver = driverFactory()
    var sherpa: SherpaPiperEngine? = null
    var kitten: SherpaKittenEngine? = null
    return try {
        val adapter = SystemTtsAdapter(driver, scratchDir)
        val packs = packsOf()
        sherpa = packs.piperEngineOrNull()
        kitten = packs.kittenEngineOrNull()
        val registry = EngineRegistry(
            listOfNotNull(
                adapter,
                sherpa?.let { speech?.forRender(it, packs) ?: it },
                kitten?.let { speech?.forRender(it, packs) ?: it },
                DebugRenderEngines.beepEngineIfDebug(debug)
            )
        )
        EngineGraph(registry, driver, sherpa, kitten)
    } catch (e: Exception) {
        quietly { sherpa?.release() }
        quietly { kitten?.release() }
        quietly { driver.shutdown() }
        throw e
    }
}

private inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
