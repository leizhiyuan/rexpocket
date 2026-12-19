package me.leaver.rexpocket.net

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.leaver.rexpocket.core.IdentitySupport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

/**
 * A box hands its node's identity file over and takes it back for the settings backup: the file of
 * the account's directory, whole or not at all, never over a login the account holds. See
 * docs/design/settings-backup.md, "Tailnet identity".
 */
@RunWith(AndroidJUnit4::class)
class TailnetIdentityFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val identity = """{"PrivateKey":"cHJpdmF0ZQ==","WgPort":51820}""".toByteArray()

    private fun box(file: String? = "config.json"): TailnetBox {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return object : TailnetBox(context) {
            override val name = "Test"
            override val stateDirectory: File get() = File(tmp.root, "node")
            override val identityFile: String? get() = file
            override fun open(config: TailnetConfig, hostname: String, events: NodeEvents): RunningNode = error("not started here")
        }
    }

    @Test
    fun anAccountsFileIsReadAndPutBackAsTheSameBytes() {
        val box = box()
        assertEquals(IdentitySupport.Yes, box.identitySupport())
        assertNull(box.readIdentity("work"))
        assertEquals(false, box.hasIdentity("work"))
        box.restoreIdentity("work", identity)
        assertEquals(true, box.hasIdentity("work"))
        assertArrayEquals(identity, box.readIdentity("work"))
        assertTrue(File(tmp.root, "node-profiles/work/config.json").isFile)
        assertFalse("no half-written file is left", File(tmp.root, "node-profiles/work/config.json.restore").exists())
        // The first account keeps the backend's own directory.
        box.restoreIdentity("", identity)
        assertTrue(File(tmp.root, "node/config.json").isFile)
    }

    @Test
    fun aLoginTheAccountHoldsIsNeverOverwritten() {
        val box = box()
        box.restoreIdentity("work", identity)
        try {
            box.restoreIdentity("work", """{"PrivateKey":"other"}""".toByteArray())
            fail("overwrote a login")
        } catch (e: TailnetException) {
            assertTrue(e.message!!.contains("already holds"))
        }
        assertArrayEquals(identity, box.readIdentity("work"))
    }

    @Test
    fun aBackendThatKeepsNoFileHereSaysSo() {
        val box = box(file = null)
        assertTrue(box.identitySupport() is IdentitySupport.No)
        assertNull(box.hasIdentity("work"))
        assertNull(box.readIdentity("work"))
        try {
            box.restoreIdentity("work", identity)
            fail("restored where no file is kept")
        } catch (e: TailnetException) {
            assertTrue(e.message!!.contains("cannot restore"))
        }
    }

    @Test
    fun anOversizedOrEmptyFileIsNotAnIdentity() {
        val box = box()
        File(tmp.root, "node").mkdirs()
        File(tmp.root, "node/config.json").writeBytes(ByteArray(0))
        assertEquals(false, box.hasIdentity(""))
        assertNull(box.readIdentity(""))
        File(tmp.root, "node/config.json").writeBytes(ByteArray(64 * 1024) { 'a'.code.toByte() })
        assertNull(box.readIdentity(""))
    }
}
