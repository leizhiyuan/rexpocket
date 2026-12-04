package me.leaver.rexpocket.ui

import android.app.Application
import android.graphics.Typeface
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.leaver.rexpocket.data.FontCatalog
import me.leaver.rexpocket.data.FontFiles
import me.leaver.rexpocket.data.FontImportException
import me.leaver.rexpocket.data.HostStore
import me.leaver.rexpocket.data.IMPORTED_FONT_PREFIX
import me.leaver.rexpocket.data.ImportedFonts
import me.leaver.rexpocket.data.SYSTEM_FONT
import me.leaver.rexpocket.data.TerminalFontAction
import me.leaver.rexpocket.data.TerminalFontError
import me.leaver.rexpocket.data.TerminalFontState
import me.leaver.rexpocket.data.downloadedTypeface
import java.io.File

/**
 * Manages terminal font selection, catalog downloads, local font imports, and cached [Typeface]s.
 */
internal class TerminalFontController(
    private val app: Application,
    private val store: HostStore,
    private val scope: CoroutineScope,
) {
    private val fontRoot = File(app.filesDir, "terminal-fonts")
    private val fontFiles = FontCatalog.fonts.associate { it.id to FontFiles(fontRoot, it) }
    private val importedFonts = ImportedFonts(File(fontRoot, "imported"))
    private val fontFaces = mutableMapOf<String, Typeface>()

    val terminalTypeface = MutableStateFlow(Typeface.MONOSPACE)
    val terminalFont = MutableStateFlow(TerminalFontState())

    fun restore() {
        scope.launch {
            val saved = store.terminalFont()
            val (restored, face) = withContext(Dispatchers.IO) {
                val available = fontFiles.filterValues { it.available() }.keys.toSet()
                val imported = importedFonts.list()
                val savedImport = imported.firstOrNull { it.id == saved }
                val font = FontCatalog.find(saved)
                val face = runCatching {
                    when {
                        savedImport != null -> importedFonts.load(savedImport)
                        font != null && saved in available -> downloadedTypeface(fontFiles.getValue(saved).directory, font)
                        else -> null
                    }
                }.getOrNull()
                val error = when {
                    saved == SYSTEM_FONT || face != null -> null
                    saved.startsWith(IMPORTED_FONT_PREFIX) -> TerminalFontError.Unreadable
                    else -> TerminalFontError.DownloadFailed
                }
                TerminalFontState(
                    selected = if (face != null) saved else SYSTEM_FONT,
                    available = available,
                    initializing = false,
                    imported = imported,
                    error = error,
                ) to face
            }
            apply(restored.selected, face ?: Typeface.MONOSPACE)
            terminalFont.value = restored
        }
    }

    fun clearError() {
        terminalFont.update { it.copy(error = null) }
    }

    fun select(id: String) {
        val state = terminalFont.value
        if (state.busy) return
        if (id == SYSTEM_FONT) {
            apply(SYSTEM_FONT, Typeface.MONOSPACE)
            terminalFont.update { it.copy(selected = SYSTEM_FONT, error = null) }
            return
        }
        val font = FontCatalog.find(id)
        val imported = state.imported.firstOrNull { it.id == id }
        if (font == null && imported == null) return
        val failure = if (font != null) TerminalFontError.DownloadFailed else TerminalFontError.Unreadable
        val downloading = font?.id?.takeIf { it !in state.available }
        change(failure, downloading = downloading) {
            val face = fontFaces[id] ?: withContext(Dispatchers.IO) {
                if (font == null) {
                    importedFonts.load(checkNotNull(imported))
                } else {
                    val files = fontFiles.getValue(id).install(progress = { progress ->
                        // A previously available family may be downloaded again if its files are damaged.
                        terminalFont.update { it.copy(downloading = font.id, progress = progress) }
                    })
                    downloadedTypeface(files, font)
                }
            }
            apply(id, face)
            terminalFont.update { it.copy(selected = id, available = it.available + listOfNotNull(font?.id)) }
        }
    }

    fun import(uri: Uri) {
        change(TerminalFontError.Unreadable, action = TerminalFontAction.Import) {
            val (font, face) = withContext(Dispatchers.IO) {
                importedFonts.install(app.contentResolver, uri)
            }
            apply(font.id, face)
            terminalFont.update { state ->
                val entries = state.imported.filterNot { it.id == font.id } + font
                state.copy(selected = font.id, imported = entries.sortedBy { it.name.lowercase() })
            }
        }
    }

    fun remove(id: String) {
        val state = terminalFont.value
        if (state.busy) return
        val imported = state.imported.firstOrNull { it.id == id }
        val cached = fontFiles[id]?.takeIf { id in state.available }
        if (imported == null && cached == null) return
        change(TerminalFontError.RemoveFailed) {
            try {
                withContext(Dispatchers.IO) {
                    if (imported != null) importedFonts.remove(imported) else checkNotNull(cached).remove()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed recursive delete may still leave a preset incomplete.
                if (cached != null && !withContext(Dispatchers.IO) { cached.available() }) {
                    forget(id)
                }
                throw e
            }
            forget(id)
        }
    }

    private fun change(
        failure: TerminalFontError,
        action: TerminalFontAction = TerminalFontAction.Change,
        downloading: String? = null,
        block: suspend () -> Unit,
    ) {
        scope.launch {
            // Results may arrive while a recreated activity is still restoring its fonts.
            if (action == TerminalFontAction.Import) terminalFont.first { !it.busy }
            if (terminalFont.value.busy) return@launch
            terminalFont.update { it.copy(action = action, downloading = downloading, progress = 0f, error = null) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                terminalFont.update { it.copy(error = (e as? FontImportException)?.reason ?: failure) }
            } finally {
                terminalFont.update { it.copy(action = null, downloading = null) }
            }
        }
    }

    private fun forget(id: String) {
        fontFaces.remove(id)
        val resetToSystem = terminalFont.value.selected == id
        if (resetToSystem) apply(SYSTEM_FONT, Typeface.MONOSPACE)
        terminalFont.update {
            it.copy(
                selected = if (resetToSystem) SYSTEM_FONT else it.selected,
                available = it.available - id,
                imported = it.imported.filterNot { font -> font.id == id },
            )
        }
    }

    private fun apply(id: String, face: Typeface) {
        fontFaces[id] = face
        terminalTypeface.value = face
        store.setTerminalFont(id)
    }
}
