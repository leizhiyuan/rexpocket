package me.leaver.rexpocket.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.BackupCrypto
import me.leaver.rexpocket.core.ExportedHost
import me.leaver.rexpocket.core.IdentityGap
import me.leaver.rexpocket.core.IdentitySupport
import me.leaver.rexpocket.core.ImportAddress
import me.leaver.rexpocket.core.SettingsFormat
import me.leaver.rexpocket.core.SettingsSnapshot
import me.leaver.rexpocket.core.TailnetChoices
import me.leaver.rexpocket.core.TailnetIdentity
import me.leaver.rexpocket.core.TailnetPolicy
import me.leaver.rexpocket.core.TailnetSetup
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The opt-in tailnet identity, on the app's real view model: put back only after the explicit
 * confirm and the warning, refused while that tailnet is in use or the phone already holds a login
 * for it, and said so when the backend cannot. See docs/design/settings-backup.md, "Tailnet identity".
 */
@RunWith(AndroidJUnit4::class)
class TailnetIdentityScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val node = FakeTailnetNode()
    private var model: RexViewModel? = null

    private val pass = "correct horse battery"
    private val state = """{"_machinekey":"TAILSCALE-NODE-KEY-MARKER","_current-profile":"cHJvZmlsZQ=="}""".toByteArray()
    private val mac = ExportedHost("mac", ImportAddress(null, "mac.tail1234.ts.net", 7297, plaintext = true), emptyList(), null, null)

    /** A backup of this phone's Tailscale node, as an earlier install of the app wrote it with Include tailnet identity. */
    private val file: String by lazy {
        SettingsFormat.write(
            SettingsSnapshot(
                hosts = listOf(mac),
                tailnets = listOf(TailnetChoices("tailscale", "Tailscale", first = true, TailnetPolicy(), TailnetSetup(hostname = "pixel-9"))),
                identities = listOf(TailnetIdentity("tailscale", "Tailscale", first = true, state)),
            ),
            passphrase = pass,
            iterations = BackupCrypto.MIN_ITERATIONS,
        ).text
    }

    private fun string(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    @After
    fun stop() {
        model?.let { m -> compose.runOnUiThread { m.disconnectAll() } }
    }

    private fun seen(text: String): Boolean = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    private fun open(joined: Boolean): RexViewModel {
        val m = tailnetModel(compose, node, listOf(TailnetSamples.macHost), joined = joined)
        model = m
        compose.setContent { RexPocketApp(m) }
        offerFile(m)
        compose.awaitThat { seen(string(R.string.backup_preview_title)) }
        return m
    }

    /**
     * The file as a share, its passphrase dialog put away at once: the dialog opens by itself on a sealed
     * file, and its focused field blinks, so the test could never wait for the app to be idle.
     */
    private fun offerFile(m: RexViewModel) = compose.runOnUiThread {
        m.settingsBackup.offerShare(ShareRequest(file, emptyList()), "text/plain") {}
        m.settingsBackup.stopAsking()
    }

    private fun unlock(m: RexViewModel) {
        assertTrue(seen(string(R.string.backup_locked_identity, 1)))
        compose.runOnUiThread { m.settingsBackup.unlock(pass) }
        compose.awaitThat { (m.settingsBackup.step.value as? BackupStep.Preview)?.secrets is BackupSecrets.Opened }
    }

    @Test
    fun anIdentityIsPutBackOnlyAfterTheWarningAndTheConfirm() {
        val m = open(joined = false)
        unlock(m)
        // The warning and the switch, off; the preview names what will happen.
        assertTrue(seen(string(R.string.backup_identity_warning)))
        assertTrue(seen(string(R.string.backup_identity_ready)))
        assertFalse((m.settingsBackup.step.value as BackupStep.Preview).restoreIdentity)
        // The rest of the import goes without it: nothing of the identity is written.
        compose.onNodeWithText(string(R.string.backup_apply)).performScrollTo().performClick()
        compose.awaitThat { m.settingsBackup.step.value == null }
        assertNull("no identity without the confirm", node.identities["tailscale"])

        // Again, confirmed.
        offerFile(m)
        compose.awaitThat { seen(string(R.string.backup_preview_title)) }
        unlock(m)
        compose.onNodeWithText(string(R.string.backup_identity_confirm)).performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue((m.settingsBackup.step.value as BackupStep.Preview).restoreIdentity)
        compose.onNodeWithText(string(R.string.backup_apply)).performScrollTo().performClick()
        compose.awaitThat { m.settingsBackup.step.value == null }
        assertNotNull(node.identities["tailscale"])
        assertArrayEquals(state, node.identities["tailscale"])
    }

    @Test
    fun anIdentityWhoseTailnetIsInUseIsRefused() {
        node.state.value = TailnetSamples.connected()
        val m = open(joined = true)
        unlock(m)
        assertTrue(seen(string(R.string.backup_identity_active)))
        // No switch to turn on: there is nothing to put back.
        assertTrue(compose.onAllNodes(hasText(string(R.string.backup_identity_confirm))).fetchSemanticsNodes().isEmpty())
        assertTrue((m.settingsBackup.step.value as BackupStep.Preview).identityPlan.none { it.status == me.leaver.rexpocket.core.IdentityStatus.Ready })
        // Even asked for (a stale preview, a file played by hand), applying writes nothing.
        compose.runOnUiThread { m.settingsBackup.confirmIdentity(true) }
        compose.runOnUiThread { m.settingsBackup.apply() }
        compose.awaitThat { m.settingsBackup.step.value == null }
        assertNull(node.identities["tailscale"])
    }

    @Test
    fun anAccountThatAlreadyHoldsALoginIsNeverOverwritten() {
        val held = """{"_machinekey":"THE-PHONES-OWN"}""".toByteArray()
        node.identities["tailscale"] = held
        val m = open(joined = false)
        unlock(m)
        assertTrue(seen(string(R.string.backup_identity_present)))
        compose.runOnUiThread { m.settingsBackup.confirmIdentity(true) }
        compose.runOnUiThread { m.settingsBackup.apply() }
        compose.awaitThat { m.settingsBackup.step.value == null }
        assertArrayEquals(held, node.identities["tailscale"])
    }

    @Test
    fun aBackendThatCannotRestoreSaysWhyAndUsesTheSetupInfoInstead() {
        node.identityCan = IdentitySupport.No(IdentityGap.AddonOld)
        val m = open(joined = false)
        unlock(m)
        assertTrue(seen(string(R.string.backup_identity_unsupported_here, string(R.string.backup_identity_gap_old))))
        assertTrue(compose.onAllNodes(hasText(string(R.string.backup_identity_confirm))).fetchSemanticsNodes().isEmpty())
        // The setup info still fills the join flow: its node name is the phone's now.
        compose.onNodeWithText(string(R.string.backup_apply)).performScrollTo().performClick()
        compose.awaitThat { m.settingsBackup.step.value == null }
        assertNull(node.identities["tailscale"])
        assertEquals("pixel-9", m.tailnet.value.hostname)
    }
}
