package me.leaver.rexpocket.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import me.leaver.rexpocket.data.KeyboardInputMode
import me.leaver.rexpocket.terminal.TerminalSession
import me.leaver.rexpocket.terminal.TerminalView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Issue #5: a composing keyboard - Gboard's Zhuyin, or Pinyin, Cangjie, a Japanese one - has to be
 * offered by the pane at all, and what it commits has to reach the program unchanged while what it
 * is still composing stays out of it. The pane here is the real terminal view with a real libghostty-vt session,
 * and the bytes it sends are what the transport would have carried to Rex.
 */
@RunWith(AndroidJUnit4::class)
class TerminalImeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sent = StringBuilder()
    private lateinit var session: TerminalSession
    private lateinit var pane: TerminalView
    private lateinit var keyboard: TerminalImeView
    private var connection: InputConnection? = null

    @Before
    fun openPane() = onMain {
        session = requireNotNull(TerminalSession.create(80, 24)) { "libghostty-vt could not make a terminal" }
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                sent.append(String(data, Charsets.UTF_8))
            }

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) = Unit
        }
        pane = TerminalView(context)
        pane.session = session
        keyboard = TerminalImeView(context)
        keyboard.pane = pane
    }

    @After
    fun closePane() = onMain {
        pane.session = null
        session.close()
    }

    private fun connect(): InputConnection = connection ?: run {
        val attrs = EditorInfo()
        keyboard.onCreateInputConnection(attrs).also { connection = it }
    }

    /** The keyboard only offers its other layouts when the field says it takes text, and not as a password. */
    @Test
    fun fieldTakesTextSoComposingKeyboardsAreOffered() {
        val attrs = EditorInfo()
        keyboard.onCreateInputConnection(attrs)

        assertTrue("The pane must be a text editor to the IME", keyboard.onCheckIsTextEditor())
        assertEquals(
            "Gboard hides its CJK layouts for a field that does not take text",
            InputType.TYPE_CLASS_TEXT,
            attrs.inputType and InputType.TYPE_MASK_CLASS,
        )
        for (password in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            assertNotEquals(
                "A password variation is what keeps Gboard on the Latin keyboard",
                password,
                attrs.inputType and InputType.TYPE_MASK_VARIATION,
            )
        }
        assertEquals(0, attrs.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        assertTrue(attrs.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        assertTrue(attrs.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
    }

    @Test
    fun voiceTypingOnlyRelaxesTheLearningFlagUntilDisabled() = onMain {
        fun options() = EditorInfo().also { keyboard.onCreateInputConnection(it) }.imeOptions
        val original = options()
        keyboard.setVoiceTyping(true)
        assertEquals(original and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING.inv(), options())
        connect().commitText("hello world", 1)
        assertEquals("hello world", sent.toString())
        keyboard.setVoiceTyping(false)
        assertEquals(original, options())
    }

    @Test
    fun keyboardInputModesSwitchInputTypeAndSurviveKeyModifierToggle() = onMain {
        fun inputType() = EditorInfo().also { keyboard.onCreateInputConnection(it) }.inputType
        assertTrue(inputType() and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        assertEquals(0, inputType() and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        assertEquals(0, inputType() and InputType.TYPE_MASK_VARIATION)

        keyboard.setInputMode(KeyboardInputMode.NoSuggestions)
        val noSuggestions = inputType()
        assertEquals(InputType.TYPE_CLASS_TEXT, noSuggestions and InputType.TYPE_MASK_CLASS)
        assertEquals(0, noSuggestions and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertTrue(noSuggestions and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertEquals(0, noSuggestions and InputType.TYPE_MASK_VARIATION)

        var modifiedCommits = 0
        keyboard.onModifiedCommit = { modifiedCommits++; true }
        connect().commitText("ls", 1)
        assertEquals(0, modifiedCommits)
        assertEquals("ls", sent.toString())

        keyboard.setKeyModifiers(true)
        assertTrue(inputType() and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        keyboard.setKeyModifiers(false)
        assertEquals(0, inputType() and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertTrue(inputType() and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)

        keyboard.setInputMode(KeyboardInputMode.Raw)
        val raw = inputType()
        assertEquals(InputType.TYPE_CLASS_TEXT, raw and InputType.TYPE_MASK_CLASS)
        assertEquals(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, raw and InputType.TYPE_MASK_VARIATION)
        assertTrue(raw and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertEquals(0, raw and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)

        // Raw mode stays raw even while key modifiers toggle on and off.
        keyboard.setKeyModifiers(true)
        assertEquals(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, inputType() and InputType.TYPE_MASK_VARIATION)
        keyboard.setKeyModifiers(false)
        assertEquals(InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, inputType() and InputType.TYPE_MASK_VARIATION)

        keyboard.setInputMode(KeyboardInputMode.Autocorrect)
        assertTrue(inputType() and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        assertEquals(0, inputType() and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        assertEquals(0, inputType() and InputType.TYPE_MASK_VARIATION)
    }

    /** The Zhuyin flow: bopomofo composes, the chosen Han characters are committed and only they are sent. */
    @Test
    fun composingStaysOutOfThePaneAndTheCommittedHanIsSent() {
        onMain {
            val ic = connect()
            ic.setComposingText("ㄨㄛˇ", 1)
            ic.setComposingText("ㄨㄛˇㄇㄣ", 1)
            assertEquals("Composing text is not input yet", "", sent.toString())

            ic.commitText("我們", 1)
            assertEquals("我們", sent.toString())
            assertEquals("e68891e58091", sent.toString().toByteArray(Charsets.UTF_8).toHex())
        }
    }

    @Test
    fun autocorrectReplacesTheWordThatAlreadyReachedTheTerminal() = onMain {
        val ic = connect()
        ic.commitText("teh", 1)
        ic.setComposingRegion(0, 3)
        ic.commitText("The ", 1)

        assertEquals("teh\u007f\u007f\u007fThe ", sent.toString())
        assertEquals("The ", ic.getTextBeforeCursor(20, 0).toString())
    }

    @Test
    fun finishingDictationSendsTheLastTranscriptOnce() = onMain {
        val ic = connect()
        ic.setComposingText("show the branch", 1)
        ic.setComposingText("show the branches", 1)
        assertEquals("", sent.toString())
        ic.finishComposingText()
        ic.finishComposingText()

        assertEquals("show the branches", sent.toString())
    }

    @Test
    fun firstSnapshotDeliversPendingInputAndAReplacementStartsFresh() = onMain {
        pane.session = null
        val ic = connect()
        ic.commitText("teh", 1)
        ic.setComposingRegion(0, 3)
        ic.commitText("The ", 1)
        assertEquals("", sent.toString())
        pane.session = session
        assertEquals("The ", sent.toString())
        pane.session = null
        pane.session = session
        assertEquals("", ic.getTextBeforeCursor(10, 0).toString())
        assertEquals("The ", sent.toString())
    }

    @Test
    fun submitBeforeTheFirstSnapshotKeepsTheTextAheadOfReturn() = onMain {
        pane.session = null
        val ic = connect()
        ic.setComposingText("pwd", 1)
        ic.performEditorAction(EditorInfo.IME_ACTION_NONE)
        ic.commitText("next", 1)
        pane.session = session
        assertEquals("pwd\rnext", sent.toString())
        assertEquals("next", ic.getTextBeforeCursor(10, 0).toString())
    }

    @Test
    fun committedNewlinesStartANewEditableLine() = onMain {
        val ic = connect()
        ic.commitText("pwd\r\nnow", 1)
        assertEquals("now", ic.getTextBeforeCursor(20, 0).toString())
        ic.setComposingRegion(0, 3)
        ic.commitText("later", 1)
        assertEquals("pwd\r\nnow" + "\u007f".repeat(3) + "later", sent.toString())
        ic.setSelection(2, 2)
        ic.commitText("\n", 1)
        assertEquals("", ic.getTextAfterCursor(20, 0).toString())
    }

    @Test
    fun narrowingDictationSendsTheFinishedPrefixImmediately() = onMain {
        val ic = connect()
        ic.setComposingText("hello world", 1)
        ic.setComposingRegion(6, 11)
        assertEquals("hello ", sent.toString())
        ic.commitText("everyone", 1)
        assertEquals("hello everyone", sent.toString())
    }

    @Test
    fun clippedUnicodeIsProtectedFromBulkCorrectionsAndSingleBackspaceStillWorks() = onMain {
        val ic = connect()
        ic.commitText("xe\u0301", 1)
        assertEquals("", ic.getTextBeforeCursor(10, 0).toString())
        ic.deleteSurroundingText(2, 0)
        assertEquals("xe\u0301", sent.toString())
        ic.deleteSurroundingText(1, 0)
        assertEquals("xe\u0301\u007f", sent.toString())
        ic.commitText("😀", 1)
        ic.setSelection(1, 1)
        ic.deleteSurroundingTextInCodePoints(1, 0)
        assertEquals("xe\u0301\u007f😀", sent.toString())
    }

    @Test
    fun compositionSurvivesSubmittingThePrecedingLineInTheSameBatch() = onMain {
        val ic = connect()
        ic.beginBatchEdit()
        ic.commitText("first\n", 1)
        ic.setComposingText("second", 1)
        ic.endBatchEdit()
        assertEquals("first\n", sent.toString())
        assertEquals("second", ic.getTextBeforeCursor(20, 0).toString())
        ic.setComposingText("second line", 1)
        ic.finishComposingText()
        assertEquals("first\nsecond line", sent.toString())
    }

    @Test
    fun deletionAroundSelectionPreservesItAndHistoryStillAcceptsDeletes() = onMain {
        val ic = connect()
        ic.commitText("abc", 1)
        ic.setSelection(0, 3)
        ic.deleteSurroundingText(1, 1)
        assertEquals("abc", ic.getSelectedText(0).toString())
        assertEquals("abc", sent.toString())
        keyboard.finishInput()
        ic.deleteSurroundingText(3, 0)
        assertEquals("abc" + "\u007f".repeat(3), sent.toString())
    }

    @Test
    fun modifierPreservesIndividualCommitsInsideABatch() = onMain {
        val writes = mutableListOf<String>()
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) { writes += data.toString(Charsets.UTF_8) }
            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) = Unit
        }
        var ctrl = true
        keyboard.onModifiedCommit = { commit ->
            (ctrl && commit == "c").also { handled ->
                if (handled) {
                    writes += "Ctrl+C"
                    ctrl = false
                }
            }
        }
        keyboard.setKeyModifiers(true)
        val ic = connect()
        ic.beginBatchEdit()
        ic.commitText("c", 1)
        ic.commitText(" ", 1)
        ic.endBatchEdit()
        assertEquals(listOf("Ctrl+C", " "), writes)
    }

    @Test
    fun longDictationCanCommitParagraphsAndUnicodeIntact() = onMain {
        val ic = connect()
        val phrase = "Fünf Häuser 🌍.\n".repeat(400)
        ic.setComposingText("Fünf", 1)
        ic.commitText(phrase, 1)
        ic.finishComposingText()
        assertEquals(phrase, sent.toString())
    }

    @Test
    fun keyboardCanReadAndCorrectAComposingWordInABatch() = onMain {
        val ic = connect()
        ic.setComposingText("teh", 1)
        val extracted = requireNotNull(ic.getExtractedText(ExtractedTextRequest(), InputConnection.GET_EXTRACTED_TEXT_MONITOR))
        assertEquals("teh", extracted.text.toString())
        assertEquals(3, extracted.selectionEnd)

        ic.beginBatchEdit()
        ic.finishComposingText()
        ic.deleteSurroundingText(3, 0)
        ic.commitText("the", 1)
        ic.commitCorrection(CorrectionInfo(0, "teh", "the"))
        ic.commitText(" ", 1)
        ic.setComposingText("n", 1)
        ic.endBatchEdit()
        assertEquals("the ", sent.toString())
        assertEquals("the n", ic.getTextBeforeCursor(10, 0).toString())
    }

    @Test
    @SdkSuppress(minSdkVersion = 34)
    fun dictationCanReplaceAnEarlierPhraseWithoutResendingTheFollowingText() = onMain {
        val ic = connect()
        ic.commitText("try 🌒 now", 1)
        ic.replaceText(4, 6, "again", 1, null)

        assertEquals("try 🌒 now" + "\u001b[D".repeat(4) + "\u007fagain", sent.toString())
        assertEquals("try again", ic.getTextBeforeCursor(20, 0).toString())
        assertEquals(" now", ic.getTextAfterCursor(20, 0).toString())
    }

    @Test
    fun enterSubmitsPendingTextAndStartsFreshKeyboardContext() = onMain {
        val ic = connect()
        ic.setComposingText("git status", 1)
        ic.performEditorAction(EditorInfo.IME_ACTION_NONE)
        assertEquals("git status\r", sent.toString())
        assertEquals("", ic.getTextBeforeCursor(20, 0).toString())
    }

    @Test
    fun dockFinishesCompositionBeforeFlushingAndSwitchingToAKeyChord() = onMain {
        val flushed = mutableListOf<String>()
        keyboard = TerminalImeView(context) { flushed += sent.toString() }.also { it.pane = pane }
        val ic = connect()
        ic.setComposingText("git", 1)
        keyboard.finishInput()
        assertEquals(listOf("git"), flushed)
        assertEquals("", ic.getTextBeforeCursor(20, 0).toString())

        val attrs = EditorInfo()
        keyboard.setKeyModifiers(true)
        keyboard.onCreateInputConnection(attrs)
        assertTrue(attrs.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        keyboard.setKeyModifiers(false)
        keyboard.onCreateInputConnection(attrs)
        assertTrue(attrs.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        assertEquals("git", sent.toString())
    }

    /**
     * What is being composed is drawn in the pane, at its cursor, and taken away again when the
     * composition ends.
     */
    @Test
    fun composingIsDrawnInThePane() {
        onMain {
            pane.measure(exactly(600), exactly(400))
            pane.layout(0, 0, 600, 400)
            val ic = connect()
            ic.commitText("ab", 1)

            val quiet = pane.render()
            ic.setComposingText("ㄨㄛˇ", 1)
            val composing = pane.render()
            ic.finishComposingText()
            val cleared = pane.render()

            assertFalse("The composing text has to be visible", quiet.sameAs(composing))
            assertTrue("And gone when the composition ends", quiet.sameAs(cleared))
        }
    }

    /** A candidate it decides not to use must leave nothing behind. */
    @Test
    fun abandonedComposingSendsNothing() {
        onMain {
            val ic = connect()
            ic.setComposingText("ㄨㄛˇ", 1)
            ic.setComposingText("", 1)
            ic.finishComposingText()
            assertEquals("", sent.toString())
        }
    }

    /** Deleting into the composition edits the composition, not the program's line. */
    @Test
    fun deletingWhileComposingLeavesTheProgramsLineAlone() {
        onMain {
            val ic = connect()
            ic.commitText("abc", 1)
            ic.setComposingText("ㄨㄛ", 1)

            ic.deleteSurroundingText(1, 0)
            assertEquals("abc", sent.toString())

            ic.finishComposingText()
            ic.deleteSurroundingText(1, 0)
            assertEquals("abcㄨ\u007f", sent.toString())
        }
    }

    /** Latin, control keys and keys the keyboard sends as events still go through as before. */
    @Test
    fun keysReachThePaneAsTheyDid() {
        onMain {
            val ic = connect()
            ic.commitText("ls -l", 1)
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))

            assertEquals("ls -l\r\u007f", sent.toString())
        }
    }

    /** A character outside the BMP is four UTF-8 bytes on the wire, as the terminal expects. */
    @Test
    fun aCodePointOutsideTheBmpIsSentWhole() {
        onMain {
            val ic = connect()
            ic.commitText("\uD840\uDC00", 1)
            assertEquals("f0a08080", sent.toString().toByteArray(Charsets.UTF_8).toHex())
        }
    }

    @Test
    fun submittingAndRebasingEditBufferInPlaceWithoutReplacingEditable() = onMain {
        val ic = connect()
        val initialBuffer = keyboard.editableText

        ic.commitText("ls", 1)
        ic.performEditorAction(EditorInfo.IME_ACTION_NONE)
        assertSame("Clearing after Enter must not call setText() / replace Editable", initialBuffer, keyboard.editableText)
        assertEquals("", ic.getTextBeforeCursor(20, 0).toString())
        assertFalse(keyboard.onTextContextMenuItem(android.R.id.undo))
        assertEquals("", ic.getTextBeforeCursor(20, 0).toString())

        ic.commitText("first\nsecond", 1)
        assertSame("Rebasing after newline must keep the same Editable instance", initialBuffer, keyboard.editableText)
        assertEquals("second", ic.getTextBeforeCursor(20, 0).toString())
    }

    @Test
    fun modifierKeyEventDoesNotFlushOrClearCurrentInput() = onMain {
        val ic = connect()
        ic.commitText("abc", 1)
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT))

        assertEquals("abc", ic.getTextBeforeCursor(20, 0).toString())
        assertEquals("abc", sent.toString())
    }

    private fun onMain(block: () -> Unit) {
        var failure: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { failure = runCatching(block).exceptionOrNull() }
        failure?.let { throw it }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    /** The pane's own picture, at the size the test laid it out at. */
    private fun TerminalView.render(): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap))
        return bitmap
    }
}
