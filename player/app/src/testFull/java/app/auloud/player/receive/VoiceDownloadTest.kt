package app.auloud.player.receive

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceDownloadTest {
    @get:Rule val root = TemporaryFolder()

    @Test
    fun rejectsUnknownDownloadWithoutLeavingStagedFiles() = runBlocking {
        val cache = root.newFolder()
        val models = File(root.root, "models")
        val outcome = installVoiceDownload("not a pack".byteInputStream(), cache, models)
        assertTrue(outcome is VoicePackOutcome.Failed)
        assertFalse(models.exists())
        assertTrue(cache.listFiles()!!.isEmpty())
    }

    @Test
    fun bothOfficialDownloadsInstallOnceAndRejectTampering() = runBlocking {
        val source = System.getenv("AULOUD_VOICE_ARCHIVES") ?: return@runBlocking
        val cache = root.newFolder()
        val models = root.newFolder()
        for (voice in VoiceDownload.entries) {
            val archive = File(source, voice.url.substringAfterLast('/'))
            assertEquals(voice.bytes, archive.length())
            suspend fun install() = archive.inputStream().use { installVoiceDownload(it, cache, models) }
            assertEquals(VoicePackOutcome.Installed(voice.pack.id, voice.pack.displayName), install())
            assertTrue(File(models, "${voice.pack.id}/${voice.pack.modelFileName}").isFile)
            assertTrue(install() is VoicePackOutcome.Duplicate)
            val damaged = archive.inputStream().use { input ->
                input.read()
                val changed = java.io.SequenceInputStream(byteArrayOf(0).inputStream(), input)
                installVoiceDownload(changed, cache, models)
            }
            assertTrue(damaged is VoicePackOutcome.Failed)
            assertTrue(cache.listFiles()!!.isEmpty())
        }
    }
}
