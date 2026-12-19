package me.leaver.rexpocket.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which kind of file a person chose, and what is said when this version cannot read it: a settings
 * backup (whatever its size or where its format sits), a plain host list (which has no settings and
 * no keys), or something else, with the format found and the one read. Sealing depends on the
 * passphrase alone. See docs/design/settings-backup.md, "Reinstall without surprises".
 */
class BackupRoutesTest {
    private val agents = ExportedHost("agents", ImportAddress("me", "agents.example.com", 22, true), emptyList(), null, null)
    private val key = SshKeys.generate("rexpocket:agents")
    private val fast = BackupCrypto.MIN_ITERATIONS

    private fun problem(text: String): SettingsProblem = when (val p = SettingsFormat.parse(text)) {
        is SettingsParse.Parsed -> throw AssertionError("expected a refusal")
        is SettingsParse.Failed -> p.problem
    }

    @Test
    fun aSettingsBackupAndAHostListAreToldApart() {
        val backup = SettingsFormat.write(SettingsSnapshot(hosts = listOf(agents))).text
        val list = HostListFormat.write(listOf(agents)).text
        // A backup carries a host list inside it, so it names both; the settings marker decides.
        assertTrue(SettingsFormat.mentionsFormat(backup))
        assertTrue(HostListFormat.mentionsFormat(backup))
        assertFalse("a plain host list is not a backup", SettingsFormat.mentionsFormat(list))
        assertTrue(HostListFormat.mentionsFormat(list))
        // org.json escapes slashes; a file written either way is the same.
        assertTrue(SettingsFormat.mentionsFormat(backup.replace("/", "\\/")))
        assertTrue(SettingsFormat.mentionsFormat(backup.replace("rexpocket-settings/1", "rexpocket-settings\\/1")))
    }

    @Test
    fun aFormatThisVersionCannotReadSaysWhichOne() {
        val newer = problem(JSONObject().put("format", "rexpocket-settings/2").toString())
        assertEquals(SettingsProblem.Kind.WrongFormat, newer.kind)
        assertEquals("rexpocket-settings/2", newer.detail)
        val list = problem(JSONObject().put("format", "rexpocket-hosts/1").toString())
        assertEquals(SettingsProblem.Kind.WrongFormat, list.kind)
        assertEquals("rexpocket-hosts/1", list.detail)
        assertEquals(SettingsProblem.Kind.MissingFormat, problem("{}").kind)
        assertEquals(SettingsProblem.Kind.NotJson, problem("not json at all").kind)
    }

    @Test
    fun aBackupAsTheFirstVersionWroteItStillLoads() {
        // The first settings format: format, appearance and hosts only; every later part is optional.
        val first = JSONObject()
            .put("format", "rexpocket-settings/1")
            .put("appearance", JSONObject().put("app", "dark").put("terminal", "app").put("text", "system"))
            .put("hosts", HostListFormat.writeList(listOf(agents), HostListRules.BACKUP).first)
            .toString()
        val parsed = (SettingsFormat.parse(first) as SettingsParse.Parsed).backup
        assertEquals(listOf("agents"), parsed.hosts.map { it.name })
        assertEquals(null, parsed.secrets)
        assertEquals(null, parsed.tailnets)
    }

    @Test
    fun theSealOpensWithThePassphraseAloneOnAnyPhone() {
        // Nothing of the old install (its Android Keystore, its signing key) is in the box: the text and the passphrase are all it needs.
        val text = SettingsFormat.write(
            SettingsSnapshot(hosts = listOf(agents), secrets = listOf(HostSecret("agents", null, key.privateKey, null))),
            passphrase = "correct horse battery", iterations = fast,
        ).text
        val copy = String(text.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
        val b = (SettingsFormat.parse(copy) as SettingsParse.Parsed).backup
        val opened = SettingsFormat.open(b, b.secrets!!, "correct horse battery") as OpenedSecrets.Opened
        assertEquals(key.privateKey, opened.hosts.getValue("agents").privateKey)
    }
}
