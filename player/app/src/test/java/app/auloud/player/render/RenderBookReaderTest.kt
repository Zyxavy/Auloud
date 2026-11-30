package app.auloud.player.render

import app.auloud.player.bundle.BundleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderBookReaderTest {

    private val dir = RenderBookFixtures.DIR
    private val warnings = mutableListOf<String>()

    private fun reader(files: Map<String, String>) =
        RenderBookReader(MapBookStorage(files.toMutableMap())) { warnings.add(it) }

    @Test
    fun readManifest_parsesStoredManifest() {
        val r = reader(mapOf("$dir/manifest.json" to RenderBookFixtures.manifest(2)))
        assertEquals(2, r.readManifest(dir)?.chapters?.size)
    }

    @Test
    fun readManifest_missingFile_isNullAndWarns() {
        val r = reader(emptyMap())
        assertNull(r.readManifest(dir))
    }

    @Test
    fun readManifest_dirEscape_isNull() {
        val r = reader(emptyMap())
        assertNull(r.readManifest("/books/../.."))
    }

    @Test
    fun dialogueFlags_marksDialogueChapters_andUnreadableAsFalse() {
        val m = BundleParser.parseText(RenderBookFixtures.manifest(3)).getOrThrow()
        val r = reader(
            mapOf(
                "$dir/text/ch1.json" to RenderBookFixtures.chapter("narrator"),
                "$dir/text/ch2.json" to RenderBookFixtures.chapter("dialogue")
                // ch3 missing
            )
        )
        val flags = r.dialogueFlags(dir, m.chapters.sortedBy { it.index })
        assertEquals(mapOf(0 to false, 1 to true, 2 to false), flags)
    }

    @Test
    fun gains_absent_isEmptyAndNull() {
        val r = reader(mapOf("$dir/manifest.json" to RenderBookFixtures.manifest(1)))
        assertTrue(r.readManifestGains(dir).isEmpty())
        assertNull(r.readManifestGainMap(dir))
    }

    @Test
    fun gains_present_convertToLinear() {
        val extra = """, "gain_db": {"narrator": 0.0, "dialogue": -6.0}"""
        val r = reader(mapOf("$dir/manifest.json" to RenderBookFixtures.manifest(1, extra = extra)))
        assertEquals(mapOf("dialogue" to -6.0, "narrator" to 0.0), r.readManifestGainMap(dir))
        val linear = r.readManifestGains(dir)
        assertEquals(1.0, linear.getValue("narrator"), 1e-9)
        assertEquals(0.501, linear.getValue("dialogue"), 1e-3)
    }
}
