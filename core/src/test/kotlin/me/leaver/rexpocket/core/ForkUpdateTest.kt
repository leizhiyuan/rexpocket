package me.leaver.rexpocket.core

import me.leaver.rexpocket.core.UpdateChannel.Preview
import me.leaver.rexpocket.core.UpdateChannel.Stable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fork's release feed as GitHub serves it for what CI publishes (docs/design/signing.md, "How
 * updates flow"), the channels over it, and the rule that only the permanent signer is accepted.
 */
class ForkUpdateTest {
    private val signer = ForkRelease.SIGNER_SHA256
    private val other = "00".repeat(32)
    private val pkg = "me.leaver.rexpocket"

    /** One release as `GET /repos/bauchdj/rexpocket/releases` returns it, with the fields the updater ignores. */
    private fun release(tag: String, prerelease: Boolean, vararg assets: String): String {
        val files = assets.joinToString(",", "[", "]") { name ->
            """{"url":"https://api.github.com/repos/bauchdj/rexpocket/releases/assets/1","id":1,"name":"$name",
                "content_type":"application/vnd.android.package-archive","state":"uploaded","size":31457280,
                "digest":"sha256:${"ab".repeat(32)}","download_count":0,
                "browser_download_url":"https://github.com/bauchdj/rexpocket/releases/download/$tag/$name"}"""
        }
        return """{"url":"https://api.github.com/repos/bauchdj/rexpocket/releases/1","id":1,"tag_name":"$tag",
            "target_commitish":"ccr-30ee0e05-w78lcg","name":"RexPocket $tag","draft":false,"prerelease":$prerelease,
            "created_at":"2026-12-19T12:00:00Z","assets":$files,"body":"Built by CI"}"""
    }

    private val all = arrayOf("rexpocket.apk", "rexpocket-netbird.apk", "rexpocket-netbird-addon.apk")

    private fun feed(vararg releases: String) = releases.joinToString(",", "[", "]")

    private fun running(name: String) = AppVersion.parse(name)!!

    @Test
    fun theFeedIsTheForksNotUpstreams() {
        assertEquals("bauchdj/rexpocket", ForkRelease.REPOSITORY)
        assertTrue(ForkRelease.FEED.startsWith("https://api.github.com/repos/bauchdj/rexpocket/releases"))
        assertTrue("leizhiyuan" !in ForkRelease.FEED && "leizhiyuan" !in ForkRelease.RELEASES_PAGE)
    }

    @Test
    fun aPreviewReleaseParsesAsAPreReleaseWithItsAssets() {
        val releases = AppRelease.parseFeed(feed(release("v0.1.4-preview.12", true, *all)))
        val preview = releases.single()
        assertEquals("v0.1.4-preview.12", preview.tag)
        assertTrue(preview.preRelease)
        assertTrue(preview.version.isPreRelease)
        assertEquals("rexpocket.apk", preview.apk?.name)
        assertEquals("https://github.com/bauchdj/rexpocket/releases/download/v0.1.4-preview.12/rexpocket.apk", preview.apk?.url)
        assertEquals(31457280L, preview.apk?.size)
        assertEquals("sha256:" + "ab".repeat(32), preview.apk?.sha256)
    }

    @Test
    fun previewsOrderByRunNumberAsNumbersAndBelowTheirFinishedRelease() {
        val v = ::running
        assertTrue(v("0.1.4-preview.9") < v("0.1.4-preview.10"))
        assertTrue(v("0.1.4-preview.10") < v("0.1.4-preview.101"))
        assertTrue(v("0.1.4-preview.500") < v("0.1.4"))
        assertTrue(v("0.1.4") < v("0.1.5-preview.1"))
        assertTrue(v("0.1.3") < v("0.1.4-preview.1"))
    }

    @Test
    fun previewChannelTakesTheNewestPreviewOrFinishedBuildAndStableOnlyFinished() {
        val releases = AppRelease.parseFeed(
            feed(
                release("v0.1.4-preview.12", true, *all),
                release("v0.1.4-preview.11", true, *all),
                release("v0.1.4", false, *all),
                release("v0.1.5-preview.13", true, *all),
            ),
        )
        val installed = running("0.1.4-preview.10")
        assertEquals("v0.1.5-preview.13", releases.newestFor(installed, Preview)?.tag)
        assertEquals("v0.1.4", releases.newestFor(installed, Stable)?.tag)
        // A finished build on the stable channel never meets a preview.
        assertNull(releases.newestFor(running("0.1.4"), Stable))
        assertEquals("v0.1.5-preview.13", releases.newestFor(running("0.1.4"), Preview)?.tag)
        // The newest preview is not offered to the build it is.
        assertNull(releases.newestFor(running("0.1.5-preview.13"), Preview))
    }

    @Test
    fun aBuildFollowsTheChannelItCameFromUntilOneIsPicked() {
        assertEquals(Preview, defaultChannel(running("0.1.4-preview.12")))
        assertEquals(Stable, defaultChannel(running("0.1.4")))
    }

    @Test
    fun aDraftIsNeverOfferedAndAReleaseWithoutTheAppApkIsSkipped() {
        val draft = release("v0.1.6", false, *all).replace("\"draft\":false", "\"draft\":true")
        val addonOnly = release("v0.1.5", false, "rexpocket-netbird-addon.apk")
        val releases = AppRelease.parseFeed(feed(draft, addonOnly, release("v0.1.4", false, *all))) { !it.contains("netbird") }
        assertEquals(listOf("v0.1.5", "v0.1.4"), releases.map { it.tag })
        assertNull(releases.first().apk)
        assertEquals("v0.1.4", releases.newestFor(running("0.1.3"), Stable)?.tag)
    }

    private fun apk(vararg signers: String, version: Long = 2000, name: String = pkg) = ApkIdentity(name, version, signers.toList())

    @Test
    fun anApkSignedByThePermanentKeyAndNewerIsAccepted() {
        assertEquals(ApkVerdict.Accepted, judgeUpdateApk(apk(signer), pkg, signer, listOf(signer), newerThan = 1500))
        // Not installed (the add-on's first install), and no version rule for it.
        assertEquals(ApkVerdict.Accepted, judgeUpdateApk(apk(signer), pkg, signer, null, newerThan = null))
        // A fingerprint written with colons and capitals is the same fingerprint.
        val spelled = signer.uppercase().chunked(2).joinToString(":")
        assertEquals(ApkVerdict.Accepted, judgeUpdateApk(apk(signer), pkg, spelled, listOf(signer), 1500))
    }

    @Test
    fun anApkSignedByAnotherKeyIsRefused() {
        assertEquals(ApkVerdict.WrongSigner, judgeUpdateApk(apk(other), pkg, signer, listOf(signer), 1500))
        // Upstream's releases, signed by its own key, are such an APK.
        assertEquals(ApkVerdict.WrongSigner, judgeUpdateApk(apk(other), pkg, signer, listOf(other), 1500))
    }

    @Test
    fun anApkWithNoReadableSignerOrSeveralIsRefused() {
        assertEquals(ApkVerdict.WrongSigner, judgeUpdateApk(apk(), pkg, signer, listOf(signer), 1500))
        assertEquals(ApkVerdict.WrongSigner, judgeUpdateApk(apk(signer, other), pkg, signer, listOf(signer), 1500))
        assertEquals(ApkVerdict.WrongSigner, judgeUpdateApk(apk(other, signer), pkg, signer, listOf(signer), 1500))
    }

    @Test
    fun anApkTheInstalledCopyCannotBeUpdatedByIsRefused() {
        // Signed right, but the phone has a build with another key (a local debug build): Android says no.
        assertEquals(ApkVerdict.InstalledSignerDiffers, judgeUpdateApk(apk(signer), pkg, signer, listOf(other), 1500))
    }

    @Test
    fun anApkOfAnotherPackageOrNotNewerIsRefused() {
        assertEquals(ApkVerdict.WrongPackage, judgeUpdateApk(apk(signer, name = "evil.app"), pkg, signer, listOf(signer), 1500))
        assertEquals(ApkVerdict.NotNewer, judgeUpdateApk(apk(signer, version = 1500), pkg, signer, listOf(signer), 1500))
        assertEquals(ApkVerdict.NotNewer, judgeUpdateApk(apk(signer, version = 28), pkg, signer, listOf(signer), 1500))
    }

    @Test
    fun theSignerIsReportedBeforeTheVersion() {
        assertEquals(ApkVerdict.WrongSigner, judgeUpdateApk(apk(other, version = 1), pkg, signer, listOf(signer), 1500))
    }

    @Test
    fun aCertificateIsFingerprintedAsLowerCaseSha256() {
        // SHA-256 of the empty input.
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", certificateSha256(ByteArray(0)))
    }
}
