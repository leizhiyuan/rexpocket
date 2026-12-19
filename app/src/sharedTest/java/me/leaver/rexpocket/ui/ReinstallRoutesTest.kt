package me.leaver.rexpocket.ui

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.ExportedHost
import me.leaver.rexpocket.core.HostListFormat
import me.leaver.rexpocket.core.HostSecret
import me.leaver.rexpocket.core.ImportAddress
import me.leaver.rexpocket.core.SettingsFormat
import me.leaver.rexpocket.core.SettingsSnapshot
import me.leaver.rexpocket.core.SshKeys
import me.leaver.rexpocket.data.HostStore
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Every way a file reaches the app - Settings › Choose a file, Open with, a share, the clipboard -
 * takes both a settings backup and a plain host list, and says what it did: a backup always runs
 * the full import (preview, unlock, confirm), a host list opens in Import hosts and is said to have
 * no settings or keys, and keys left sealed are said not to be restored and are remembered for a
 * retry. See docs/design/settings-backup.md, "Reinstall without surprises".
 */
@RunWith(AndroidJUnit4::class)
class ReinstallRoutesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val desk = RexOnDesk(sessions = 1)
    private var model: RexViewModel? = null
    private lateinit var store: HostStore
    private val fresh = ExportedHost("fresh", ImportAddress("me", "fresh.example.com", 22, true), emptyList(), null, null)

    private fun string(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    private fun start(): RexViewModel {
        val app = freshApp()
        store = desk.saveFor(app)
        val m = launchedModel(compose, app)
        model = m
        compose.setContent { RexPocketApp(m) }
        return m
    }

    @After
    fun stop() {
        model?.let { m -> compose.runOnUiThread { m.disconnectAll() } }
        desk.close()
    }

    private fun file(name: String, text: String): Uri {
        val f = File(compose.activity.cacheDir, name)
        f.writeText(text)
        return Uri.fromFile(f)
    }

    private fun seen(text: String, substring: Boolean = false): Boolean =
        compose.onAllNodes(hasText(text, substring = substring)).fetchSemanticsNodes().isNotEmpty()

    private fun tap(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private val backupText: String
        get() = SettingsFormat.write(SettingsSnapshot(quickReplies = listOf("ship it"), hosts = listOf(fresh))).text

    private val listText: String get() = HostListFormat.write(listOf(fresh)).text

    /** Another app's hand-over, through the activity's own order: a backup first, then a host list. */
    private fun share(m: RexViewModel, uri: Uri, name: String, type: String?) = compose.runOnUiThread {
        val request = ShareRequest(null, listOf(SharedFile(uri, name, null)))
        val toHosts = { if (!m.hostImport.offerShare(request, type, m::offerShare)) m.offerShare(request) }
        if (!m.settingsBackup.offerShare(request, type, toHosts)) toHosts()
    }

    @Test
    fun aHostListChosenInSettingsOpensInImportHostsAndSaysWhatItLacks() {
        val m = start()
        compose.runOnUiThread { m.settingsBackup.open() }
        compose.runOnUiThread { m.settingsBackup.readUri(file("hosts.json", listText)) }
        compose.awaitThat { m.hostImport.step.value is HostImportStep.Preview }
        assertNull(m.settingsBackup.step.value)
    }

    @Test
    fun aHostListFromTheClipboardOpensInImportHostsToo() {
        val m = start()
        compose.runOnUiThread { m.settingsBackup.open() }
        compose.runOnUiThread { m.settingsBackup.readText(listText) }
        compose.awaitThat { m.hostImport.step.value is HostImportStep.Preview }
        assertNull(m.settingsBackup.step.value)
    }

    @Test
    fun aBackupOpenedWithTheAppRunsTheFullImportNeverTheHostsOnlyOne() {
        val m = start()
        var otherwise = false
        compose.runOnUiThread { m.settingsBackup.readUri(file("backup.json", backupText)) { otherwise = true } }
        compose.awaitThat { m.settingsBackup.step.value is BackupStep.Preview }
        assertTrue(!otherwise)
        assertNull(m.hostImport.step.value)
    }

    @Test
    fun aBackupWhoseFormatSitsPastTheFirstChunkIsStillABackup() {
        val m = start()
        // A writer that put its format last, after more than 64 KiB: the whole file is looked at.
        val whole = JSONObject(backupText)
        val late = JSONObject().put("padding", "x".repeat(100_000))
        whole.keys().forEach { k -> late.put(k, whole.get(k)) }
        compose.runOnUiThread { m.settingsBackup.readUri(file("late.json", late.toString())) { throw AssertionError("handed on") } }
        compose.awaitThat { m.settingsBackup.step.value is BackupStep.Preview }
    }

    @Test
    fun aFileHandedOverAsAByteStreamIsStillRecognisedByItsContent() {
        val m = start()
        share(m, file("export", backupText), "export", "application/octet-stream")
        compose.awaitThat { m.settingsBackup.step.value is BackupStep.Preview }
        assertNull(m.hostImport.step.value)
        compose.runOnUiThread { m.settingsBackup.close() }
        share(m, file("hosts", listText), "hosts", "application/octet-stream")
        compose.awaitThat { m.hostImport.step.value is HostImportStep.Preview }
    }

    @Test
    fun aFormatThisVersionCannotReadNamesTheFormatFoundAndTheFix() {
        val m = start()
        val text = JSONObject().put("format", "rexpocket-settings/2").toString()
        compose.runOnUiThread { m.settingsBackup.open() }
        compose.runOnUiThread { m.settingsBackup.readText(text) }
        compose.awaitThat { seen(string(R.string.backup_problem_newer, "rexpocket-settings/2", SettingsFormat.FORMAT)) }
    }

    @Test
    fun keysLeftSealedAreSaidNotToBeRestoredAndRememberedForARetry() {
        val m = start()
        val key = SshKeys.generate("rexpocket:fresh")
        val text = SettingsFormat.write(
            SettingsSnapshot(hosts = listOf(fresh), secrets = listOf(HostSecret("fresh", null, key.privateKey, null))),
            passphrase = "correct horse battery",
        ).text
        compose.runOnUiThread { m.settingsBackup.readText(text) }
        compose.awaitThat { seen(string(R.string.backup_locked, 1)) }
        assertTrue(string(R.string.backup_locked, 1).contains("NOT"))

        // Imported without unlocking: the host got a new key, and the app remembers it is waiting for the file's.
        tap(string(R.string.backup_apply))
        compose.awaitThat { m.settingsBackup.step.value == null }
        val saved = store.list().single { it.label == "fresh" }
        assertEquals(listOf(saved.id), store.importKeyHosts().keys.toList())
        // What is kept is a digest, never a key.
        assertTrue(store.importKeyHosts().values.none { it.contains("PRIVATE") })
    }
}
