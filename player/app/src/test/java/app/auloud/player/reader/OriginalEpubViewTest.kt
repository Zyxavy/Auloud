package app.auloud.player.reader

import app.auloud.player.bundle.Sentence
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

    @Test
    fun commonOpeningUsesLongerContextAndStopsAtSpineBoundary() {
        val opening = listOf("Wait!", "The last train left for Wales.", "Another section begins here.")
        assertEquals(1, uniqueEpubSection(opening, sequenceOf(
            "<p>Wait! Come here.</p>",
            "<p>WAIT... The last train left for Wales!</p>",
            "<p>Another section begins here.</p>"
        )))
    }

    @Test
    fun openingContextSkipsRepeatedHeadingAndExcludedFormText() {
        val source = "<h1>Home</h1><form>Hidden</form><p>Home! We arrived.</p>"
        val sentences = listOf(Sentence(1, "narrator", text = "Home!"), Sentence(2, "narrator", text = "We arrived."))
        val ranges = epubRanges(sentences, sequenceOf(source)).getValue(0)
        val doc = Jsoup.parse(epubLayoutHtml(source, ranges))
        assertEquals("Home", doc.selectFirst("p #auloud-1")?.text())
        assertEquals("We arrived", doc.selectFirst("p #auloud-2")?.text())
    }

    @Test
    fun repeatedSentencesHaveDistinctTargetsAcrossSectionsAndInlineStyles() {
        val source = "<p>Come <em>back</em> now! Come back now?</p>"
        val sentences = (1..3).map { Sentence(it, "narrator", text = "COME BACK NOW.") }
        val mapping = epubRanges(sentences, sequenceOf(source, "<p>Come back now.</p>"))
        assertEquals(listOf(1, 2), mapping.getValue(0).map { it.sid })
        assertEquals(listOf(3), mapping.getValue(1).map { it.sid })
        val doc = Jsoup.parse(epubLayoutHtml(source, mapping.getValue(0)))
        assertEquals("Come back now! Come back now?", doc.body().text())
        assertEquals("Come", doc.getElementById("auloud-1")?.text())
        assertEquals("back", doc.selectFirst("em .extra-auloud-1")?.text())
        assertEquals("Come back now", doc.getElementById("auloud-2")?.text())
        assertTrue(doc.selectFirst("style")!!.data().contains(":target"))
    }
}
