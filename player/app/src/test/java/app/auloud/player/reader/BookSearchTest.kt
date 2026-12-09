package app.auloud.player.reader

import app.auloud.player.storage.BundleStorage
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSearchTest {
    private fun search(files: MutableMap<String, String>): BookSearch {
        val storage = mockk<BundleStorage> {
            every { exists(any()) } answers { firstArg<String>().removePrefix("/book/") in files }
            every { sizeBytes(any()) } returns null
            every { readText(any()) } answers { files.getValue(firstArg<String>().removePrefix("/book/")) }
        }
        return BookSearch(storage, "/book")
    }

    private fun manifest(vararg chapters: String) = """
        {"spec_version":"2.0","id":"book","title":"Example","type":"epub","render_state":"partial",
         "chapters":[${chapters.joinToString(",")}]}
    """.trimIndent()

    private fun entry(index: Int, rendered: Boolean = false): String {
        val audio = if (rendered) ""","audio":"audio/$index.mp3","duration_ms":3000""" else ""
        return """{"index":$index,"title":"Chapter $index","text":"text/$index.json"$audio}"""
    }

    private fun chapter(index: Int, lines: List<String>, rendered: Boolean = false): String {
        val sentences = lines.mapIndexed { i, line ->
            val timing = if (rendered) ""","start_ms":${i * 500},"end_ms":${(i + 1) * 500}""" else ""
            """{"sid":${i + 1},"text":"$line","speaker":"narrator"$timing}"""
        }
        val duration = if (rendered) ""","duration_ms":3000""" else ""
        return """{"spec_version":"2.0","chapter":$index,"title":"Chapter $index"$duration,
            "blocks":[{"id":1,"type":"para","sentences":[${sentences.joinToString(",")}]}]}"""
    }

    @Test
    fun bookWideSearchReturnsChapterScopedMatchesAndOpensContext() = runBlocking {
        val files = mutableMapOf(
            "manifest.json" to manifest(entry(7, rendered = true), entry(2)),
            "text/2.json" to chapter(2, listOf("First context.", "The RED door.", "First ending.")),
            "text/7.json" to chapter(7, listOf("Later context.", "A red door.", "Later ending."), rendered = true)
        )
        val search = search(files)
        val found = checkNotNull(search.find(" red door "))
        assertEquals(listOf(
            BookSearchHit(0, "Chapter 2", 2, "The RED door."),
            BookSearchHit(1, "Chapter 7", 2, "A red door.")
        ), found.hits)
        val live = checkNotNull(search.passage(found.hits.first(), "red door"))
        assertEquals(listOf("First context."), live.before)
        assertNull(live.startMs)
        val rendered = checkNotNull(search.passage(found.hits.last(), "red door"))
        assertEquals("A red door.", rendered.match)
        assertEquals(listOf("Later ending."), rendered.after)
        assertEquals(500L, rendered.startMs)

        files["text/7.json"] = chapter(7, listOf("Later context.", "A different red door."), rendered = true)
        assertNull(search.passage(found.hits.last(), "red door"))
    }

    @Test
    fun missingAndPageOnlyChaptersDoNotLookLikeNormalNoMatches() = runBlocking {
        val files = mutableMapOf(
            "manifest.json" to manifest(entry(1), entry(2)),
            "text/1.json" to """{"spec_version":"1.0","chapter":1,"title":"PDF","pages":[]}"""
        )
        val search = search(files)
        val unavailable = checkNotNull(search.find("door"))
        assertFalse(unavailable.hasText)
        assertEquals(1, unavailable.skipped)
        files["text/2.json"] = chapter(2, listOf("A window."))
        val noMatch = checkNotNull(search.find("door"))
        assertTrue(noMatch.hasText)
        assertEquals(0, noMatch.skipped)
        assertTrue(noMatch.hits.isEmpty())
    }

    @Test
    fun manyMatchesKeepOnlyTheFirstHundredShortExcerpts() = runBlocking {
        val text = "x".repeat(280) + " a red door " + "y".repeat(280)
        val search = search(mutableMapOf(
            "manifest.json" to manifest(entry(1)),
            "text/1.json" to chapter(1, List(103) { text })
        ))
        val found = checkNotNull(search.find("red door"))
        assertTrue(found.limited)
        assertEquals(100, found.hits.size)
        assertEquals((1..100).toList(), found.hits.map { it.sid })
        assertTrue(found.hits.all { it.excerpt.length <= 152 && it.excerpt.contains("red door") })
    }
}
