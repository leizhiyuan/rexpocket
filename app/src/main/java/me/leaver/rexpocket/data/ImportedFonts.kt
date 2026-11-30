package me.leaver.rexpocket.data

import android.content.ContentResolver
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.math.abs

internal const val IMPORTED_FONT_PREFIX = "custom-"
internal data class ImportedFont(val id: String, val name: String)
internal class FontImportException(val reason: TerminalFontError) : IOException()

internal class ImportedFonts(private val root: File) {
    fun list(): List<ImportedFont> {
        val directories = root.listFiles().orEmpty()
        directories.filter { it.name.startsWith(IMPORT_TEMP_PREFIX) || it.name.startsWith(REMOVE_TEMP_PREFIX) }
            .forEach { it.deleteRecursively() }
        return directories.filter { it.name.startsWith(IMPORTED_FONT_PREFIX) }
            .mapNotNull(::entry)
            .sortedBy { it.name.lowercase() }
    }

    fun install(resolver: ContentResolver, uri: Uri): Pair<ImportedFont, Typeface> = install(
        openSource = { resolver.openInputStream(uri) },
        queryName = {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && cursor.columnCount > 0) cursor.getString(0) else null
            }
        },
        pathSegment = uri.lastPathSegment,
    ) { file -> readTypeface(file).also(::checkMonospace) }

    /** Validates the staged file before publishing or replacing an imported font. */
    internal fun <T> install(
        openSource: () -> InputStream?,
        queryName: () -> String?,
        pathSegment: String?,
        validate: (File) -> T,
    ): Pair<ImportedFont, T> {
        check(root.isDirectory || root.mkdirs())
        val staging = Files.createTempDirectory(root.toPath(), IMPORT_TEMP_PREFIX).toFile()
        try {
            val file = File(staging, FONT_FILE)
            val id = IMPORTED_FONT_PREFIX + copyFont(openSource, file)
            val validated = validate(file)
            val directory = File(root, id)
            entry(directory)?.let {
                // Metadata can survive a corrupt font. Replace the cached file with the verified copy.
                check(file.renameTo(File(directory, FONT_FILE)))
                return it to validated
            }

            val imported = ImportedFont(id, displayName(queryName, pathSegment))
            File(staging, NAME_FILE).writeText(imported.name)
            check(directory.deleteRecursively())
            check(staging.renameTo(directory))
            return imported to validated
        } finally {
            staging.deleteRecursively()
        }
    }

    fun load(font: ImportedFont): Typeface = readTypeface(File(File(root, font.id), FONT_FILE))

    fun remove(font: ImportedFont) {
        val directory = File(root, font.id)
        if (!directory.exists()) return
        val removed = Files.createTempDirectory(root.toPath(), REMOVE_TEMP_PREFIX).toFile()
        try {
            check(directory.renameTo(File(removed, font.id)))
        } finally {
            removed.deleteRecursively()
        }
    }

    private fun entry(directory: File): ImportedFont? = try {
        val file = File(directory, FONT_FILE)
        val name = File(directory, NAME_FILE)
        if (file.isFile && file.length() in 1..MAX_BYTES && name.isFile && name.length() in 1..MAX_NAME_BYTES) {
            ImportedFont(directory.name, name.readText())
        } else null
    } catch (_: IOException) {
        null
    }

    private fun displayName(queryName: () -> String?, pathSegment: String?): String {
        val queried = runCatching(queryName).getOrNull()
        val raw = queried?.takeIf { it.isNotBlank() } ?: pathSegment
        val base = raw.orEmpty().substringAfterLast('/').substringAfterLast('\\').trim()
        return base.replace(Regex("\\.(ttf|otf)$", RegexOption.IGNORE_CASE), "")
            .filterNot { it.isISOControl() }.trim().take(MAX_NAME_CHARS).ifEmpty { "Font" }
    }

    private fun copyFont(openSource: () -> InputStream?, target: File): String {
        val source = openSource() ?: throw FontImportException(TerminalFontError.Unreadable)
        val digest = MessageDigest.getInstance("SHA-256")
        source.use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(8192)
                var bytes = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count
                    if (bytes > MAX_BYTES) throw FontImportException(TerminalFontError.TooLarge)
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                }
                if (bytes == 0L) throw FontImportException(TerminalFontError.Unreadable)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readTypeface(file: File): Typeface = Typeface.Builder(file).build()
        ?: throw FontImportException(TerminalFontError.Unreadable)

    private fun checkMonospace(face: Typeface) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
            typeface = face
            textSize = 100f
        }
        val cell = paint.measureText("M")
        if (cell <= 0f || (' '..'~').any { abs(paint.measureText(it.toString()) - cell) > cell * 0.01f }) {
            throw FontImportException(TerminalFontError.Proportional)
        }
    }

    private companion object {
        const val IMPORT_TEMP_PREFIX = ".import-"
        const val REMOVE_TEMP_PREFIX = ".remove-"
        const val FONT_FILE = "font"
        const val NAME_FILE = "name"
        const val MAX_NAME_CHARS = 150
        const val MAX_NAME_BYTES = MAX_NAME_CHARS * 4L // UTF-8 uses at most four bytes per code point.
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}
