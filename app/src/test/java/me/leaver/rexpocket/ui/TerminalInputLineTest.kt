package me.leaver.rexpocket.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalInputLineTest {
    @Test
    fun compoundGlyphsAreSentIntactAndOnlyTheFollowingRunCanBeRevised() {
        for (glyph in listOf("e\u0301", "👍🏽", "👩‍💻", "🇩🇪", "\u0301")) {
            val word = "x${glyph}teh"
            val edit = TerminalInputLine().edit(word, word.length)
            assertEquals(word, edit.insert)
            assertEquals("teh", edit.line.text)
            assertTrue(edit.line.clipped)
            val fix = edit.line.edit("The", 3)
            assertEquals(0, fix.moveBefore)
            assertEquals(3, fix.backspaces)
            assertEquals("The", fix.insert)
        }
    }

    @Test
    fun newlineInTheMiddleOnlyRetainsCharactersActuallyTypedOnTheNewLine() {
        val edit = TerminalInputLine("left right", 4).edit("left\nnew right", 8)
        assertEquals("\nnew", edit.insert)
        assertEquals(0, edit.moveAfter)
        assertEquals("new", edit.line.text)
        assertEquals(3, edit.line.cursor)
    }

    @Test
    fun aSingleSupplementaryCharacterRemainsEditableAsOneKey() {
        val edit = TerminalInputLine("try 🌒 now", 10).edit("try 🌕 now", 6)
        assertEquals(-4, edit.moveBefore)
        assertEquals(1, edit.backspaces)
        assertEquals("🌕", edit.insert)
        assertEquals("try 🌕 now", edit.line.text)
    }

    @Test
    fun composingRegionKeepsOnlyThePreviouslyDeliveredPartItCovers() {
        val corrected = TerminalInputLine("teh", 3).compose("the n", 4, 5, lastCommit = "the ")
        assertEquals("the ", corrected.line.text)
        assertEquals("n", corrected.preview)
        val marked = TerminalInputLine("teh now", 7).compose("the now", 0, 3, lastCommit = null)
        assertEquals("teh now", marked.line.text)
        assertEquals("the", marked.preview)
        val afterDeletion = TerminalInputLine("abc", 3).compose("ac", 1, 2, lastCommit = null)
        assertEquals("ac", afterDeletion.line.text)
        assertEquals("", afterDeletion.preview)
    }

    @Test
    fun aCompositionCanFinishWithoutWritingAnAmbiguousIntermediateTranscript() {
        val pending = TerminalInputLine().compose("x", 0, 1, lastCommit = "e\u0301abc")
        assertEquals("", pending.insert)
        assertEquals("x", pending.preview)
        assertEquals("x", pending.line.edit("x", 1).insert)
    }
}
