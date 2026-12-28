package app.auloud.player.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfSelectionTest {

    private fun lineGlyphs(
        text: String,
        left: Float,
        top: Float,
        charWidth: Float = 0.015f,
        height: Float = 0.02f,
        trailingNewline: Boolean = true
    ): List<PdfGlyph> {
        val out = ArrayList<PdfGlyph>(text.length + 1)
        var x = left
        for (ch in text) {
            out.add(PdfGlyph(ch.toString(), x, top, x + charWidth, top + height))
            x += charWidth
        }
        if (trailingNewline) out.add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
        return out
    }

    private fun verticalLineGlyphs(
        text: String,
        left: Float,
        startY: Float,
        stepY: Float,
        width: Float = 0.02f,
        charHeight: Float = 0.015f,
        trailingNewline: Boolean = true
    ): List<PdfGlyph> {
        val out = ArrayList<PdfGlyph>(text.length + 1)
        var y = startY
        for (ch in text) {
            val top = if (stepY >= 0f) y else y - charHeight
            val bottom = if (stepY >= 0f) y + charHeight else y
            out.add(PdfGlyph(ch.toString(), left, top, left + width, bottom))
            y += stepY
        }
        if (trailingNewline) out.add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
        return out
    }

    @Test
    fun visibleOffsetPrefersHeadingAboveEarlierFootnote() {
        val selection = PdfSelection(lineGlyphs("Footnote.", .1f, .8f, trailingNewline = true) +
            lineGlyphs("Title", .6f, .1f))
        assertEquals(selection.text.indexOf("Title"), selection.firstVisibleOffset(0f, 0f, 1f, 1f))
        assertEquals(0, selection.firstVisibleOffset(0f, .7f, 1f, 1f))
    }

    @Test
    fun visibleOffsetUsesCleanedReadingOrderAndGlyphCenters() {
        val selection = PdfSelection(
            lineGlyphs("First", 0.1f, 0.1f) + lineGlyphs("A  B", 0.1f, 0.4f, charWidth = 0.1f)
        )
        assertEquals(0, selection.firstVisibleOffset(0f, 0f, 1f, 1f))
        assertEquals(selection.text.indexOf('A'), selection.firstVisibleOffset(0f, 0.2f, 1f, 1f))
        assertEquals(selection.text.indexOf('B'), selection.firstVisibleOffset(0.16f, 0.2f, 1f, 1f))
        assertNull(selection.firstVisibleOffset(0.16f, 0.2f, 0.44f, 1f))
        assertNull(selection.firstVisibleOffset(0f, 0.415f, 1f, 1f))
        assertNull(selection.firstVisibleOffset(0f, 0f, 0f, 1f))
    }

    @Test
    fun roundTripHitWordSentenceAndMultiLineBoxes() {
        val glyphs = buildList {
            addAll(lineGlyphs("Dr. Smith arrived early.", 0.10f, 0.10f))
            addAll(lineGlyphs("He didn't wait for the", 0.10f, 0.14f))
            addAll(lineGlyphs("ferry. Next line starts.", 0.10f, 0.18f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        assertFalse(selection.uncertain)
        assertEquals(
            "Dr. Smith arrived early. He didn't wait for the ferry. Next line starts.",
            selection.text
        )

        // Tap inside "Smith" -> hits exact character, resolves word and full Dr. sentence.
        val smithHit = selection.hit(0.10f + 5.5f * 0.015f, 0.11f)
        assertNotNull(smithHit)
        assertEquals('m', selection.text[smithHit!!])
        assertEquals("Smith", selection.text.substring(selection.word(smithHit)))
        val firstSentence = selection.sentence(smithHit)
        assertEquals("Dr. Smith arrived early.", selection.text.substring(firstSentence))
        val firstBoxes = selection.boxes(firstSentence)
        assertEquals(1, firstBoxes.size)
        assertEquals(0.10f, firstBoxes[0].left, 0.0001f)
        assertEquals(0.10f, firstBoxes[0].top, 0.0001f)
        assertEquals(0.10f + 24 * 0.015f, firstBoxes[0].right, 0.0001f)
        assertEquals(0.12f, firstBoxes[0].bottom, 0.0001f)

        // Contraction word stays intact; wrapped second sentence produces 2 line boxes stopping at "ferry.".
        val didntHit = selection.hit(0.10f + 7.5f * 0.015f, 0.15f)
        assertNotNull(didntHit)
        assertEquals("didn't", selection.text.substring(selection.word(didntHit!!)))
        val secondSentence = selection.sentence(didntHit)
        assertEquals("He didn't wait for the ferry.", selection.text.substring(secondSentence))
        val secondBoxes = selection.boxes(secondSentence)
        assertEquals(2, secondBoxes.size)
        assertEquals("He didn't wait for the", secondBoxes[0].text)
        assertEquals(0.14f, secondBoxes[0].top, 0.0001f)
        assertEquals("ferry.", secondBoxes[1].text)
        assertEquals(0.18f, secondBoxes[1].top, 0.0001f)
        assertEquals(0.10f + 6 * 0.015f, secondBoxes[1].right, 0.0001f)

        // Margins, blank regions and non-finite coordinates return null.
        assertNull(selection.hit(0.02f, 0.11f))
        assertNull(selection.hit(0.85f, 0.11f))
        assertNull(selection.hit(0.20f, 0.60f))
        assertNull(selection.hit(Float.NaN, 0.11f))
        assertNull(selection.hit(0.20f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun dehyphenatesWrappedWordsAndKeepsReversibleLineBoxes() {
        val glyphs = buildList {
            addAll(lineGlyphs("The keeper checks the light-", 0.10f, 0.10f))
            addAll(lineGlyphs("house before dark.", 0.10f, 0.14f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        assertFalse(selection.uncertain)
        assertEquals("The keeper checks the lighthouse before dark.", selection.text)

        val lighthouseStart = selection.text.indexOf("lighthouse")
        val wordRange = selection.word(lighthouseStart + 4)
        assertEquals("lighthouse", selection.text.substring(wordRange))
        assertEquals(wordRange, selection.word(lighthouseStart + 5))

        // Tapping the dropped hyphen glyph still maps into "lighthouse".
        val hyphenX = 0.10f + 27.5f * 0.015f
        val hyphenHit = selection.hit(hyphenX, 0.11f)
        assertNotNull(hyphenHit)
        assertEquals(wordRange, selection.word(hyphenHit!!))

        // Line rectangles for "lighthouse" cover "light-" (including the hyphen) and "house".
        val boxes = selection.boxes(wordRange)
        assertEquals(2, boxes.size)
        assertEquals(0.10f + 22 * 0.015f, boxes[0].left, 0.0001f)
        assertEquals(0.10f + 28 * 0.015f, boxes[0].right, 0.0001f)
        assertEquals(0.10f, boxes[0].top, 0.0001f)
        assertEquals(0.10f, boxes[1].left, 0.0001f)
        assertEquals(0.10f + 5 * 0.015f, boxes[1].right, 0.0001f)
        assertEquals(0.14f, boxes[1].top, 0.0001f)
    }

    @Test
    fun preservesNonWordHyphensAndHandlesSoftHyphenAndVisualWraps() {
        val glyphs = buildList {
            // Double hyphen, space-hyphen, digit hyphen, uppercase next, paragraph break: kept.
            addAll(lineGlyphs("wait--", 0.10f, 0.08f))
            addAll(lineGlyphs("now 2020-", 0.10f, 0.11f))
            addAll(lineGlyphs("2021 New-", 0.10f, 0.14f))
            addAll(lineGlyphs("York end-", 0.10f, 0.17f))
            add(PdfGlyph("\n", 0f, 0f, 0f, 0f))
            // Visual wrap without explicit newline + soft hyphen.
            addAll(lineGlyphs("co\u00AD", 0.10f, 0.23f, trailingNewline = false))
            addAll(lineGlyphs("operate river-", 0.10f, 0.27f, trailingNewline = false))
            addAll(lineGlyphs("bank.", 0.10f, 0.31f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        assertFalse(selection.uncertain)
        assertEquals("wait-- now 2020- 2021 New- York end-\n\ncooperate riverbank.", selection.text)

        val secondParaOffset = selection.text.indexOf("cooperate")
        assertEquals("cooperate riverbank.", selection.text.substring(selection.sentence(secondParaOffset)))
        assertEquals("cooperate", selection.text.substring(selection.word(secondParaOffset + 2)))
        assertEquals("riverbank", selection.text.substring(selection.word(selection.text.indexOf("riverbank") + 5)))
    }

    @Test
    fun expandsLigaturesReversiblyWithSubGlyphHitInterpolation() {
        val glyphs = listOf(
            PdfGlyph("o", 0.10f, 0.10f, 0.12f, 0.12f),
            PdfGlyph("\uFB03", 0.12f, 0.10f, 0.18f, 0.12f),
            PdfGlyph("c", 0.18f, 0.10f, 0.20f, 0.12f),
            PdfGlyph("e", 0.20f, 0.10f, 0.22f, 0.12f),
            PdfGlyph(" ", 0.22f, 0.10f, 0.23f, 0.12f),
            PdfGlyph("b", 0.23f, 0.10f, 0.25f, 0.12f),
            PdfGlyph("u", 0.25f, 0.10f, 0.27f, 0.12f),
            PdfGlyph("t", 0.27f, 0.10f, 0.29f, 0.12f),
            PdfGlyph("t", 0.29f, 0.10f, 0.31f, 0.12f),
            PdfGlyph("e", 0.31f, 0.10f, 0.33f, 0.12f),
            PdfGlyph("r", 0.33f, 0.10f, 0.35f, 0.12f),
            PdfGlyph("-", 0.35f, 0.10f, 0.37f, 0.12f),
            PdfGlyph("\n", 0f, 0f, 0f, 0f),
            PdfGlyph("\uFB02", 0.10f, 0.14f, 0.14f, 0.16f),
            PdfGlyph("y", 0.14f, 0.14f, 0.16f, 0.16f),
            PdfGlyph(" ", 0.16f, 0.14f, 0.17f, 0.16f),
            PdfGlyph("\uFB01", 0.17f, 0.14f, 0.20f, 0.16f),
            PdfGlyph("r", 0.20f, 0.14f, 0.22f, 0.16f),
            PdfGlyph("\uFB06", 0.22f, 0.14f, 0.26f, 0.16f),
            PdfGlyph(".", 0.26f, 0.14f, 0.27f, 0.16f)
        )
        val selection = PdfSelection(glyphs)
        assertFalse(selection.uncertain)
        assertEquals("office butterfly first.", selection.text)

        // Sub-glyph interpolation across "ffi" (0.12..0.18 -> offsets 1, 2, 3).
        assertEquals(1, selection.hit(0.13f, 0.11f))
        assertEquals(2, selection.hit(0.15f, 0.11f))
        assertEquals(3, selection.hit(0.17f, 0.11f))
        assertEquals("office", selection.text.substring(selection.word(2)))

        val officeBoxes = selection.boxes(selection.word(2))
        assertEquals(1, officeBoxes.size)
        assertEquals(0.10f, officeBoxes[0].left, 0.0001f)
        assertEquals(0.22f, officeBoxes[0].right, 0.0001f)

        val butterflyRange = selection.word(selection.text.indexOf("butterfly") + 6)
        assertEquals("butterfly", selection.text.substring(butterflyRange))
        assertEquals(2, selection.boxes(butterflyRange).size)
    }

    @Test
    fun distinguishesRepeatedPhrasesOnDifferentLines() {
        val glyphs = buildList {
            addAll(lineGlyphs("The same bell rings.", 0.10f, 0.10f))
            addAll(lineGlyphs("The same bell rings.", 0.10f, 0.15f, trailingNewline = false))
        }
        val selection = PdfSelection(glyphs)
        assertFalse(selection.uncertain)
        assertEquals("The same bell rings. The same bell rings.", selection.text)

        val firstHit = selection.hit(0.15f, 0.11f)!!
        val secondHit = selection.hit(0.15f, 0.16f)!!
        assertTrue(firstHit < 20)
        assertTrue(secondHit >= 21)

        val firstBoxes = selection.boxes(selection.sentence(firstHit))
        val secondBoxes = selection.boxes(selection.sentence(secondHit))
        assertEquals(1, firstBoxes.size)
        assertEquals(1, secondBoxes.size)
        assertEquals(0.10f, firstBoxes[0].top, 0.0001f)
        assertEquals(0.15f, secondBoxes[0].top, 0.0001f)
    }

    @Test
    fun flagsTwoColumnColumnFirstAndRowFirstLayoutsAsUncertainWithoutBridgingGutter() {
        // Column-first (PDF1 fixture page 4 shape): down column 1, then jump up to column 2.
        val colFirst = buildList {
            addAll(lineGlyphs("Page four begins here.", 0.10f, 0.06f))
            addAll(lineGlyphs("Column 1 begins.", 0.10f, 0.14f))
            addAll(lineGlyphs("Ferry at noon.", 0.10f, 0.18f))
            addAll(lineGlyphs("Column 2 begins.", 0.55f, 0.14f))
            addAll(lineGlyphs("Ferry at noon.", 0.55f, 0.18f, trailingNewline = false))
        }
        val selColFirst = PdfSelection(colFirst)
        assertTrue(selColFirst.uncertain)
        val col2Hit = selColFirst.hit(0.60f, 0.15f)!!
        val col2Sentence = selColFirst.sentence(col2Hit)
        assertEquals("Column 2 begins.", selColFirst.text.substring(col2Sentence))
        val col2Boxes = selColFirst.boxes(col2Sentence)
        assertEquals(1, col2Boxes.size)
        assertEquals(0.55f, col2Boxes[0].left, 0.0001f)
        assertNull(selColFirst.hit(0.45f, 0.15f))

        // Row-first (interleaved across gutter without newline).
        val rowFirst = buildList {
            addAll(lineGlyphs("Left one.", 0.10f, 0.14f, trailingNewline = false))
            add(PdfGlyph(" ", 0f, 0f, 0f, 0f))
            addAll(lineGlyphs("Right one.", 0.55f, 0.14f))
            addAll(lineGlyphs("Left two.", 0.10f, 0.18f, trailingNewline = false))
            add(PdfGlyph(" ", 0f, 0f, 0f, 0f))
            addAll(lineGlyphs("Right two.", 0.55f, 0.18f, trailingNewline = false))
        }
        val selRowFirst = PdfSelection(rowFirst)
        assertTrue(selRowFirst.uncertain)
        val leftHit = selRowFirst.hit(0.12f, 0.15f)!!
        val leftBoxes = selRowFirst.boxes(selRowFirst.sentence(leftHit))
        assertEquals(1, leftBoxes.size)
        assertTrue(leftBoxes[0].right < 0.30f)
        assertNull(selRowFirst.hit(0.42f, 0.15f))
    }

    @Test
    fun flagsReversedLinesAndScrambledGlyphsAsUncertain() {
        val reversedLines = buildList {
            addAll(lineGlyphs("Bottom line first.", 0.10f, 0.50f))
            addAll(lineGlyphs("Top line second.", 0.10f, 0.10f, trailingNewline = false))
        }
        assertTrue(PdfSelection(reversedLines).uncertain)

        val scrambledLine = buildList {
            addAll(lineGlyphs("right", 0.45f, 0.20f, trailingNewline = false))
            add(PdfGlyph(" ", 0f, 0f, 0f, 0f))
            addAll(lineGlyphs("left", 0.10f, 0.20f, trailingNewline = false))
        }
        assertTrue(PdfSelection(scrambledLine).uncertain)

        val overlapping = listOf(
            PdfGlyph("A", 0.10f, 0.10f, 0.12f, 0.12f),
            PdfGlyph("B", 0.101f, 0.101f, 0.121f, 0.121f)
        )
        assertTrue(PdfSelection(overlapping).uncertain)
    }

    @Test
    fun handlesRotatedVerticalSingleColumnPagesCleanly() {
        // 90-degree rotation: lines progress right-to-left in X, glyphs advance top-to-bottom in Y.
        val rot90 = buildList {
            addAll(verticalLineGlyphs("First line.", left = 0.80f, startY = 0.10f, stepY = 0.015f))
            addAll(verticalLineGlyphs("Second line.", left = 0.74f, startY = 0.10f, stepY = 0.015f, trailingNewline = false))
        }
        val sel90 = PdfSelection(rot90)
        assertFalse(sel90.uncertain)
        assertEquals("First line. Second line.", sel90.text)
        val hit90 = sel90.hit(0.81f, 0.10f + 2.5f * 0.015f)!!
        assertEquals("First", sel90.text.substring(sel90.word(hit90)))
        val boxes90 = sel90.boxes(sel90.sentence(hit90))
        assertEquals(1, boxes90.size)
        assertEquals(0.80f, boxes90[0].left, 0.0001f)
        assertEquals(0.82f, boxes90[0].right, 0.0001f)

        // 270-degree rotation: lines progress left-to-right in X, glyphs advance bottom-to-top in Y.
        val rot270 = buildList {
            addAll(verticalLineGlyphs("Alpha.", left = 0.12f, startY = 0.80f, stepY = -0.015f))
            addAll(verticalLineGlyphs("Beta.", left = 0.18f, startY = 0.80f, stepY = -0.015f, trailingNewline = false))
        }
        val sel270 = PdfSelection(rot270)
        assertFalse(sel270.uncertain)
        assertEquals("Alpha. Beta.", sel270.text)
        val hit270 = sel270.hit(0.19f, 0.80f - 1.5f * 0.015f)!!
        assertEquals("Beta", sel270.text.substring(sel270.word(hit270)))
    }

    @Test
    fun handlesEmptyWhitespaceOnlyAndOutOfBoundsGracefully() {
        val empty = PdfSelection(emptyList())
        assertEquals("", empty.text)
        assertFalse(empty.uncertain)
        assertNull(empty.hit(0.5f, 0.5f))
        assertTrue(empty.sentence(0).isEmpty())
        assertTrue(empty.word(0).isEmpty())
        assertTrue(empty.boxes(0..0).isEmpty())

        val spacesOnly = PdfSelection(listOf(PdfGlyph("  \r\n\t\u00A0", 0f, 0f, 0f, 0f)))
        assertEquals("", spacesOnly.text)
        assertFalse(spacesOnly.uncertain)

        val single = PdfSelection(lineGlyphs("  Hello\t\u00A0world!  ", 0.10f, 0.10f, trailingNewline = false))
        assertEquals("Hello world!", single.text)
        assertFalse(single.uncertain)
        assertTrue(single.sentence(-1).isEmpty())
        assertTrue(single.sentence(single.text.length).isEmpty())
        assertTrue(single.word(-1).isEmpty())
        assertTrue(single.word(single.text.length).isEmpty())
        assertTrue(single.boxes(IntRange.EMPTY).isEmpty())
        assertTrue(single.boxes(100..110).isEmpty())
        // Punctuation and space offsets snap to adjacent word.
        assertEquals("world", single.text.substring(single.word(single.text.lastIndex)))
        assertEquals("Hello", single.text.substring(single.word(5)))
    }
}
