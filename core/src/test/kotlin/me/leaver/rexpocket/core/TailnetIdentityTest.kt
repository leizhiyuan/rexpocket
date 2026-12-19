package me.leaver.rexpocket.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/**
 * The settings backup's tailnet setup (always exported, never a secret) and its opt-in node
 * identity (sealed with the SSH credentials' passphrase scheme): both round-trip, a wrong
 * passphrase opens nothing, an identity whose account is in use is refused, an older file still
 * imports, and no secret is in the JSON unless it was asked for. See docs/design/settings-backup.md.
 */
class TailnetIdentityTest {
    private val fast = BackupCrypto.MIN_ITERATIONS
    private val pass = "correct horse battery"

    private val agents = ExportedHost("agents", ImportAddress(null, "agents.example.ts.net", 7297, plaintext = true), emptyList(), null, null)

    // Markers a secret would show up as in the file's text.
    private val netbirdKey = "NETBIRD-WG-PRIVATE-MARKER-0123456789abcdef="
    private val tailscaleKey = "TAILSCALE-NODE-KEY-MARKER-9876543210"
    private val netbirdConfig = """{"PrivateKey":"$netbirdKey","ManagementURL":{"Scheme":"https","Host":"nb.example.com:443"},"WgPort":51820}"""
    private val tailscaleState = """{"_machinekey":"$tailscaleKey","_current-profile":"cHJvZmlsZQ=="}"""

    private val ts = TailnetChoices("tailscale", "Tailscale", first = true, TailnetPolicy(), TailnetSetup(hostname = "pixel-8"))
    private val tsWork = TailnetChoices("tailscale", "Work", first = false, TailnetPolicy(), TailnetSetup(hostname = "pixel-8"))
    private val addon = TailnetChoices(
        "netbird-addon", "Netbird (add-on)", first = true, TailnetPolicy(),
        TailnetSetup(hostname = "pixel-8", managementUrl = "https://nb.example.com:33073", joined = true),
    )

    private val tsIdentity = TailnetIdentity("tailscale", "Tailscale", first = true, tailscaleState.toByteArray())
    private val nbIdentity = TailnetIdentity("netbird-addon", "Netbird (add-on)", first = true, netbirdConfig.toByteArray())

    private fun snapshot(vararg identities: TailnetIdentity, tailnets: List<TailnetChoices> = listOf(ts, addon)) =
        SettingsSnapshot(hosts = listOf(agents), tailnets = tailnets, identities = identities.toList())

    private fun parsed(text: String): SettingsBackup = when (val p = SettingsFormat.parse(text)) {
        is SettingsParse.Parsed -> p.backup
        is SettingsParse.Failed -> throw AssertionError("refused: ${p.problem}")
    }

    private fun problem(text: String): SettingsProblem = when (val p = SettingsFormat.parse(text)) {
        is SettingsParse.Parsed -> throw AssertionError("expected a refusal")
        is SettingsParse.Failed -> p.problem
    }

    private fun plainFile(edit: JSONObject.() -> Unit = {}): String = JSONObject(SettingsFormat.write(snapshot()).text).apply(edit).toString()

    // ---- setup info: always exported, never a secret -------------------------------------------

    @Test
    fun theSetupOfEveryAccountRoundTripsWithoutAnySecret() {
        val text = SettingsFormat.write(snapshot(tailnets = listOf(ts, tsWork, addon))).text
        val back = parsed(text).tailnets!!
        assertEquals(listOf(ts, tsWork, addon), back)
        // The backend, the account, the node's name, the management server and whether it was joined.
        val accounts = JSONObject(text).getJSONObject("tailnets").getJSONArray("accounts")
        val setup = accounts.getJSONObject(2).getJSONObject("setup")
        assertEquals("pixel-8", setup.getString("hostname"))
        assertEquals("https://nb.example.com:33073", setup.getString("managementUrl"))
        assertTrue(setup.getBoolean("joined"))
        assertEquals("netbird-addon", accounts.getJSONObject(2).getString("backend"))
        // Names and choices only: never a key, a sign-in, a setup key.
        for (word in listOf("authKey", "setupKey", "privateKey", "PrivateKey", "nodeKey", "secrets")) assertFalse(word, text.contains(word))
    }

    @Test
    fun theJoinFlowIsPrefilledFromTheJoinedAccountElseTheFirstWithASetup() {
        assertEquals(addon, joinPrefill(listOf(ts, addon)))
        assertEquals(ts, joinPrefill(listOf(tsWork.copy(setup = null), ts)))
        assertEquals(tsWork, joinPrefill(listOf(tsWork, ts)))
        assertNull(joinPrefill(listOf(ts.copy(setup = null))))
        assertNull(joinPrefill(null))
    }

    @Test
    fun aManagementServerIsOnlyKeptForNetbirdAndOnlyAsAServerAddress() {
        // Tailscale's control server is not the app's to change: dropped, not refused.
        val onTailscale = plainFile {
            getJSONObject("tailnets").getJSONArray("accounts").getJSONObject(0).getJSONObject("setup").put("managementUrl", "https://login.example.com")
        }
        assertEquals("", parsed(onTailscale).tailnets!![0].setup!!.managementUrl)
        fun refused(url: Any): String? = problem(
            plainFile { getJSONObject("tailnets").getJSONArray("accounts").getJSONObject(1).getJSONObject("setup").put("managementUrl", url) },
        ).field
        // A login in the address, another scheme, spaces, no host, a number, too long.
        assertEquals("tailnets.accounts[2].setup.managementUrl", refused("https://me:secret@nb.example.com"))
        assertEquals("tailnets.accounts[2].setup.managementUrl", refused("ftp://nb.example.com"))
        assertEquals("tailnets.accounts[2].setup.managementUrl", refused("https://nb example.com"))
        assertEquals("tailnets.accounts[2].setup.managementUrl", refused("https://"))
        assertEquals("tailnets.accounts[2].setup.managementUrl", refused(7))
        assertEquals("tailnets.accounts[2].setup.managementUrl", refused("https://nb.example.com/" + "a".repeat(300)))
    }

    @Test
    fun aSetupOutsideTheRulesIsRefusedWithWhere() {
        fun with(edit: JSONObject.() -> Unit) = problem(plainFile { edit(getJSONObject("tailnets").getJSONArray("accounts").getJSONObject(0).getJSONObject("setup")) })
        assertEquals("tailnets.accounts[1].setup.hostname", with { put("hostname", "a\u0007b") }.field)
        assertEquals("tailnets.accounts[1].setup.hostname", with { put("hostname", "x".repeat(101)) }.field)
        assertEquals("tailnets.accounts[1].setup.hostname", with { put("hostname", 5) }.field)
        assertEquals("tailnets.accounts[1].setup.joined", with { put("joined", "yes") }.field)
        // Joined once only: two accounts cannot both be the one in use.
        val twice = plainFile { getJSONObject("tailnets").getJSONArray("accounts").getJSONObject(0).getJSONObject("setup").put("joined", true) }
        assertEquals("tailnets.accounts[2].setup.joined", problem(twice).field)
        val notObject = plainFile { getJSONObject("tailnets").getJSONArray("accounts").getJSONObject(0).put("setup", "pixel-8") }
        assertEquals("tailnets.accounts[1].setup", problem(notObject).field)
    }

    @Test
    fun anOlderFileWithoutAnySetupStillImportsAndChangesNothingOfIt() {
        val older = plainFile {
            getJSONObject("tailnets").getJSONArray("accounts").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).remove("setup") }
        }
        val back = parsed(older)
        assertTrue(back.tailnets!!.all { it.setup == null })
        val plan = (ImportPlan.of(HostImportParse.Parsed(back.hosts), emptyList()) as HostImportPlan.Planned).plan
        assertTrue(settingChanges(back, CurrentSettings(), plan).none { it.key == SettingKey.TailnetSetup })
        // And a file of the very first shape, with no tailnets at all.
        assertNull(parsed(plainFile { remove("tailnets") }).tailnets)
    }

    @Test
    fun theJoinSetupIsShownAsAChangeOnlyOnAPhoneThatIsNotJoined() {
        val back = parsed(SettingsFormat.write(snapshot()).text)
        val plan = (ImportPlan.of(HostImportParse.Parsed(back.hosts), emptyList()) as HostImportPlan.Planned).plan
        fun changes(now: TailnetJoinNow) = settingChanges(back, CurrentSettings(tailnetJoin = now), plan).filter { it.key == SettingKey.TailnetSetup }

        val fresh = changes(TailnetJoinNow()).single()
        assertEquals(TailnetJoin("tailscale", "", "", ""), fresh.old)
        assertEquals(TailnetJoin("netbird-addon", "Netbird (add-on)", "pixel-8", "https://nb.example.com:33073"), fresh.new)
        // Already set up that way: nothing to show.
        assertTrue(changes(TailnetJoinNow("netbird-addon", "pixel-8", "https://nb.example.com:33073")).isEmpty())
        // A joined phone keeps its tailnet: the file's setup is not offered.
        assertTrue(changes(TailnetJoinNow("tailscale", "mine", "", joined = true)).isEmpty())
        // Everything but the account matches: switching to the file's joined account is still a change to show.
        val same = TailnetJoinNow("netbird-addon", "pixel-8", "https://nb.example.com:33073", account = "Work", accountFirst = false)
        assertEquals("Work", changes(same).single().old.let { (it as TailnetJoin).account })
        assertTrue(changes(same.copy(account = "Netbird (add-on)", accountFirst = true)).isEmpty())
    }

    @Test
    fun aSetupIsExportedOnlyAsAnImportTakesIt() {
        val login = TailnetChoices(
            "netbird", "Netbird", first = true, TailnetPolicy(),
            TailnetSetup(hostname = "n".repeat(150), managementUrl = "https://me:hunter2@nb.example.com"),
        )
        val text = SettingsFormat.write(snapshot(tailnets = listOf(login))).text
        // A login typed into the management address is never written, and the file still imports.
        assertFalse(text.contains("hunter2"))
        val setup = parsed(text).tailnets!!.single().setup!!
        assertEquals("", setup.managementUrl)
        assertEquals(100, setup.hostname.length)
    }

    // ---- identity: opt-in, sealed ----------------------------------------------------------------

    @Test
    fun identitiesRoundTripThroughTheSealedBox() {
        val export = SettingsFormat.write(snapshot(tsIdentity, nbIdentity), passphrase = pass, iterations = fast)
        assertEquals(2, export.sealedTailnets)
        val b = parsed(export.text)
        assertEquals(2, b.secrets!!.tailnets)
        assertEquals(0, b.secrets!!.hosts)
        val opened = SettingsFormat.open(b, b.secrets!!, pass) as OpenedSecrets.Opened
        assertEquals(listOf(tsIdentity, nbIdentity), opened.tailnets)
        assertArrayEquals(nbIdentity.data, opened.tailnets[1].data)
        assertTrue(opened.hosts.isEmpty())
        // The setup rode along in the clear: the identity is only what a node needs to be itself.
        assertEquals(listOf(ts, addon), b.tailnets)
    }

    @Test
    fun theSshCredentialsAndTheIdentitiesShareOneBoxAndOnePassphrase() {
        val agentsKey = SshKeys.generate("rexpocket:agents")
        val ssh = agents.copy(address = ImportAddress("me", "agents.example.com", 22, true))
        val snapshot = SettingsSnapshot(
            hosts = listOf(ssh), tailnets = listOf(ts),
            secrets = listOf(HostSecret("agents", null, agentsKey.privateKey, null)), identities = listOf(tsIdentity),
        )
        val b = parsed(SettingsFormat.write(snapshot, passphrase = pass, iterations = fast).text)
        assertEquals(1, b.secrets!!.hosts)
        assertEquals(1, b.secrets!!.tailnets)
        val opened = SettingsFormat.open(b, b.secrets!!, pass) as OpenedSecrets.Opened
        assertEquals(setOf("agents"), opened.hosts.keys)
        assertEquals(listOf(tsIdentity), opened.tailnets)
    }

    @Test
    fun aWrongPassphraseOpensNoIdentity() {
        val b = parsed(SettingsFormat.write(snapshot(tsIdentity), passphrase = pass, iterations = fast).text)
        for (wrong in listOf("Correct horse battery", "correct horse batter", "")) {
            try {
                SettingsFormat.open(b, b.secrets!!, wrong)
                fail("opened with \"$wrong\"")
            } catch (e: WrongPassphraseException) {
                // The identity stays sealed.
            }
        }
    }

    @Test
    fun noSecretIsInTheJsonUnlessItWasAskedFor() {
        fun leaks(text: String): List<String> {
            val b64 = Base64.getEncoder()
            val secrets = listOf(
                netbirdKey, tailscaleKey, "PrivateKey", "_machinekey",
                b64.encodeToString(tsIdentity.data), b64.encodeToString(nbIdentity.data),
                b64.encodeToString(netbirdKey.toByteArray()), b64.encodeToString(tailscaleKey.toByteArray()),
            )
            // Every string of the document, wherever it sits, not just the text.
            val strings = ArrayList<String>()
            fun walk(v: Any?) {
                when (v) {
                    is JSONObject -> v.keys().forEach { k -> strings += k; walk(v.opt(k)) }
                    is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i))
                    is String -> strings += v
                }
            }
            walk(JSONObject(text))
            return secrets.filter { s -> text.contains(s) || strings.any { it.contains(s) } }
        }

        // No passphrase: identities handed in are not written, and nothing is sealed.
        val bare = SettingsFormat.write(snapshot(tsIdentity, nbIdentity))
        assertEquals(0, bare.sealedTailnets)
        assertTrue(leaks(bare.text).isEmpty())
        assertFalse(JSONObject(bare.text).has("secrets"))
        // A passphrase for the SSH keys alone, with no identity asked for: none is in the box.
        val keysOnly = SettingsFormat.write(snapshot(), passphrase = pass, iterations = fast)
        assertEquals(0, keysOnly.sealedTailnets)
        assertEquals(0, JSONObject(keysOnly.text).getJSONObject("secrets").getInt("tailnets"))
        assertTrue(leaks(keysOnly.text).isEmpty())
        // Asked for: sealed, so still not a word of it in the file, and nothing opens without the passphrase.
        val sealed = SettingsFormat.write(snapshot(tsIdentity, nbIdentity), passphrase = pass, iterations = fast)
        assertEquals(2, JSONObject(sealed.text).getJSONObject("secrets").getInt("tailnets"))
        assertTrue(leaks(sealed.text).isEmpty())
    }

    @Test
    fun anIdentityThatIsNotAFileOfItsBackendIsNeverExported() {
        val notJson = TailnetIdentity("tailscale", "Tailscale", true, "not json".toByteArray())
        val empty = TailnetIdentity("tailscale", "Work", false, "{}".toByteArray())
        val noKey = TailnetIdentity("netbird", "Netbird", true, """{"WgPort":1}""".toByteArray())
        val huge = TailnetIdentity("tailscale", "Big", false, ("""{"k":"""" + "a".repeat(TailnetIdentityRules.MAX_BYTES) + """"}""").toByteArray())
        val export = SettingsFormat.write(snapshot(notJson, empty, noKey, huge, nbIdentity), passphrase = pass, iterations = fast)
        assertEquals(1, export.sealedTailnets)
        val b = parsed(export.text)
        assertEquals(listOf(nbIdentity), (SettingsFormat.open(b, b.secrets!!, pass) as OpenedSecrets.Opened).tailnets)
    }

    /** A box as the first version of the identity-less format sealed it: only `hosts`, no `tailnets` in it or its header. */
    private fun oldBox(): String {
        val root = JSONObject(SettingsFormat.write(snapshot(), passphrase = pass, iterations = fast).text)
        val box = BackupCrypto.seal("""{"hosts":[]}""".toByteArray(), pass, SettingsFormat.SECRETS_AAD, fast)
        root.put(
            "secrets",
            JSONObject().put("kdf", BackupCrypto.KDF).put("iterations", box.iterations).put("salt", Base64.getEncoder().encodeToString(box.salt))
                .put("cipher", BackupCrypto.CIPHER).put("nonce", Base64.getEncoder().encodeToString(box.nonce))
                .put("hosts", 0).put("data", Base64.getEncoder().encodeToString(box.data)),
        )
        return root.toString()
    }

    @Test
    fun anOlderFileWithItsSealedBoxStillImportsWithNoIdentity() {
        val b = parsed(oldBox())
        assertEquals(0, b.secrets!!.tailnets)
        val opened = SettingsFormat.open(b, b.secrets!!, pass) as OpenedSecrets.Opened
        assertTrue(opened.tailnets.isEmpty())
        assertTrue(opened.hosts.isEmpty())
    }

    @Test
    fun aBoxWhoseIdentitiesAreNotWhatTheyShouldBeIsABadFile() {
        fun open(plain: String): OpenedSecrets {
            val box = BackupCrypto.seal(plain.toByteArray(), pass, SettingsFormat.SECRETS_AAD, fast)
            return SettingsFormat.open(parsed(SettingsFormat.write(snapshot()).text), SealedSecrets(box, 0, 1), pass)
        }
        fun entry(backend: String, name: String, data: String) =
            """{"hosts":[],"tailnets":[{"backend":"$backend","name":"$name","first":true,"data":"${Base64.getEncoder().encodeToString(data.toByteArray())}"}]}"""
        assertTrue(open(entry("tailscale", "Tailscale", tailscaleState)) is OpenedSecrets.Opened)
        for (bad in listOf(
            entry("netbird", "Netbird", """{"WgPort":1}"""), // no private key
            entry("tailscale", "Tailscale", "not json"),
            entry("tailscale", "", tailscaleState),
            """{"hosts":[],"tailnets":{}}""",
            """{"hosts":[],"tailnets":[{"backend":"tailscale","name":"T","first":true,"data":"***"}]}""",
        )) {
            val r = open(bad)
            assertTrue(bad, r is OpenedSecrets.Failed && r.problem.field == "secrets.tailnets")
        }
        // The same account twice.
        val twice = """{"hosts":[],"tailnets":[""" + entry("tailscale", "Tailscale", tailscaleState).substringAfter("[").substringBeforeLast("]") +
            "," + entry("tailscale", "tailscale", tailscaleState).substringAfter("[").substringBeforeLast("]") + "]}"
        assertTrue(open(twice) is OpenedSecrets.Failed)
        // A backend this version does not know is a newer app's: left out, not a bad file.
        val newer = open(entry("wireguard", "Home", "whatever")) as OpenedSecrets.Opened
        assertTrue(newer.tailnets.isEmpty())
    }

    // ---- refusing an identity -------------------------------------------------------------------

    private fun facts(support: IdentitySupport = IdentitySupport.Yes, active: Boolean = false, present: Boolean? = false) =
        IdentityFacts(support, active, present)

    @Test
    fun anIdentityWhoseTailnetIsActiveIsRefusedAndOnePhoneHoldsALoginForIsNeverOverwritten() {
        val plan = planIdentities(listOf(tsIdentity, nbIdentity)) { if (it === tsIdentity) facts(active = true, present = true) else facts() }
        assertEquals(IdentityStatus.Active, plan[0].status)
        assertEquals(IdentityStatus.Ready, plan[1].status)
        val held = planIdentities(listOf(tsIdentity)) { facts(present = true) }.single()
        assertEquals(IdentityStatus.Present, held.status)
        // A node that cannot say whether it holds one is asked at restore, which refuses an existing one itself.
        assertEquals(IdentityStatus.Ready, planIdentities(listOf(nbIdentity)) { facts(present = null) }.single().status)
    }

    @Test
    fun aBackendThatCannotRestoreSaysWhyAndFallsBackToSetupInfo() {
        for (gap in IdentityGap.entries) {
            val p = planIdentities(listOf(nbIdentity)) { facts(support = IdentitySupport.No(gap), active = true, present = true) }.single()
            // Not supported beats active: the reason is the one the person can act on.
            assertEquals(IdentityStatus.Unsupported, p.status)
            assertEquals(gap, p.gap)
        }
    }

    @Test
    fun theIdentityRulesNameEachBackendsFile() {
        assertTrue(TailnetIdentityRules.valid("tailscale", tailscaleState.toByteArray()))
        assertFalse(TailnetIdentityRules.valid("tailscale", ByteArray(0)))
        assertFalse(TailnetIdentityRules.valid("tailscale", "[]".toByteArray()))
        assertTrue(TailnetIdentityRules.valid("netbird", netbirdConfig.toByteArray()))
        assertTrue(TailnetIdentityRules.valid("netbird-addon", netbirdConfig.toByteArray()))
        assertFalse(TailnetIdentityRules.valid("netbird", """{"PrivateKey":""}""".toByteArray()))
        assertFalse(TailnetIdentityRules.valid("netbird", tailscaleState.toByteArray()))
        assertFalse(TailnetIdentityRules.valid("wireguard", tailscaleState.toByteArray()))
    }

    @Test
    fun anIdentityIsNeverPrintedNorCompared() {
        assertFalse(tsIdentity.toString().contains(tailscaleKey))
        assertFalse(nbIdentity.toString().contains(netbirdKey))
        assertEquals(tsIdentity, TailnetIdentity("tailscale", "Tailscale", true, tailscaleState.toByteArray()))
        assertTrue(tsIdentity != TailnetIdentity("tailscale", "Tailscale", true, nbIdentity.data))
    }
}
