package app.auloud.player.render

import android.net.Uri
import app.auloud.player.storage.BundleStorage

/** In-memory book files plus manifest and chapter builders for the render collaborators' JVM tests. */
internal class MapBookStorage(val files: MutableMap<String, String> = mutableMapOf()) : BundleStorage {
    override fun listBundleDirs(root: String): List<String> = emptyList()
    override fun readText(path: String): String =
        files[path] ?: throw java.io.IOException("missing: $path")
    override fun exists(path: String): Boolean = files.containsKey(path)
    override fun audioUri(bundleDir: String, relPath: String): Uri =
        throw UnsupportedOperationException("not used")
    override fun coverUri(bundleDirPath: String, coverRel: String): String? = null
}

internal object RenderBookFixtures {
    const val DIR = "/books/b1"

    /** 2.0 manifest: chapters at [rendered] positions carry audio, the rest are unrendered. */
    fun manifest(
        chapterCount: Int,
        rendered: Set<Int> = emptySet(),
        extra: String = "",
        id: String = "b1"
    ): String {
        val chapters = (1..chapterCount).joinToString(",") { n ->
            val audio = if ((n - 1) in rendered) """, "audio": "audio/ch$n.m4a", "duration_ms": 60000""" else ""
            """{"index": $n, "title": "Ch $n", "text": "text/ch$n.json"$audio}"""
        }
        return """{
          "spec_version": "2.0", "id": "$id", "title": "T", "type": "epub",
          "render_state": "none",
          "voices": {
            "narrator": {"engine": "system", "voice": "narr", "speed": 1.0, "pitch": 1.0},
            "dialogue": {"engine": "system", "voice": "dial", "speed": 1.0, "pitch": 1.0}
          }$extra,
          "chapters": [$chapters]
        }"""
    }

    fun chapter(speaker: String): String = """{"spec_version": "1.0", "chapter": 1, "title": "Ch",
        "duration_ms": 1000, "blocks": [{"id": 1, "type": "para", "sentences": [
        {"sid": 1, "speaker": "$speaker", "start_ms": 0, "end_ms": 1000, "text": "Hi. "}]}]}"""
}
