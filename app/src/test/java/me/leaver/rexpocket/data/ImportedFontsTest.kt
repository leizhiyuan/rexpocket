package me.leaver.rexpocket.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ImportedFontsTest {
    @get:Rule val temp = TemporaryFolder()
    private val contents = "font data"

    private fun install(
        queryName: () -> String? = { "Example.ttf" },
        validate: (File) -> String = { it.readText() },
    ): Pair<ImportedFont, String> = ImportedFonts(temp.root).install(
        openSource = { contents.byteInputStream() },
        queryName = queryName,
        pathSegment = "downloads/Fallback.OTF",
        validate = validate,
    )

    @Test fun reimportReplacesCorruptNonemptyCopy() {
        val (original, _) = install()
        val storedFont = File(File(temp.root, original.id), "font")
        storedFont.writeText("corrupt font data")

        val (restored, validated) = install(queryName = { "Renamed.ttf" })

        assertEquals(original, restored)
        assertEquals(contents, validated)
        assertEquals(contents, storedFont.readText())
        assertEquals(listOf(original.id), temp.root.list()?.toList())
    }

    @Test fun rejectedImportLeavesNoLiveOrStagingEntry() {
        val failure = assertThrows(FontImportException::class.java) {
            install(validate = { throw FontImportException(TerminalFontError.Proportional) })
        }

        assertEquals(TerminalFontError.Proportional, failure.reason)
        assertEquals(emptyList<String>(), temp.root.list()?.toList())
    }

    @Test fun failedNameLookupUsesUriFilename() {
        val (font, _) = install(queryName = { throw SecurityException("Metadata unavailable") })

        assertEquals("Fallback", font.name)
        assertEquals("Fallback", File(File(temp.root, font.id), "name").readText())
    }

    @Test fun blankNameUsesUriFilename() {
        val (font, _) = install(queryName = { "  \t" })

        assertEquals("Fallback", font.name)
    }
}
