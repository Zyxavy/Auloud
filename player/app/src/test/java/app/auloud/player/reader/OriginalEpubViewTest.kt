package app.auloud.player.reader

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalEpubViewTest {
    @Test
    fun onlyCanonicalLocalAssetPathsAreAllowed() {
        assertEquals("OPS/a picture.png", epubLocalPath("https://auloud-epub.invalid/OPS/a%20picture.png"))
        assertNull(epubLocalPath("https://auloud-epub.invalid/OPS/%2e%2e/a.css"))
        assertNull(epubLocalPath("https://auloud-epub.invalid/OPS/dir%5caway.css"))
        assertNull(epubLocalPath("https://external.example/OPS/a.png"))
        assertNull(epubLocalPath("file:///data/a.png"))
    }

    @Test
    fun originalLayoutKeepsPublisherStyleAndDisablesActiveContent() {
        val html = epubLayoutHtml("""
            <html><head><link rel="stylesheet" href="style.css"><script>doSomething()</script></head>
            <body><p class="verse"><em>Poem</em></p><iframe src="https://external.example"></iframe></body></html>
        """.trimIndent())
        val doc = Jsoup.parse(html)
        assertEquals("style.css", doc.selectFirst("link")?.attr("href"))
        assertEquals("Poem", doc.selectFirst("p.verse em")?.text())
        assertTrue(doc.select("script, iframe").isEmpty())
        assertTrue(doc.selectFirst("meta[http-equiv]")?.attr("content")?.contains("default-src 'none'") == true)
    }

    @Test
    fun chapterMappingRequiresAUniqueTextMatch() {
        val excerpt = "They crossed the garden and waited quietly by the old wooden gate."
        val section = "<p>They crossed the garden and waited <em>quietly</em> by the old wooden gate.</p>"
        assertEquals(1, uniqueEpubSection(listOf(excerpt), sequenceOf("<p>Different text.</p>", section)))
        assertNull(uniqueEpubSection(listOf(excerpt), sequenceOf(section, section)))
        assertNull(uniqueEpubSection(listOf(excerpt), sequenceOf("<p>Another chapter.</p>")))
    }
}
