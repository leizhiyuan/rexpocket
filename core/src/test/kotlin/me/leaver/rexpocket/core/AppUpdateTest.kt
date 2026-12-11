package me.leaver.rexpocket.core

import me.leaver.rexpocket.core.UpdateChannel.Preview
import me.leaver.rexpocket.core.UpdateChannel.Stable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {

    private val validHex = "a".repeat(64)
    private val validDigest = "sha256:$validHex"

    private fun feed(vararg releases: String): String = releases.joinToString(",", "[", "]")

    private fun release(
        tag: String,
        prerelease: Boolean = false,
        draft: Boolean = false,
        asset: String? = "RexPocket-$tag.apk",
        url: String? = asset?.let { "https://example.test/$it" },
        size: Long = 42,
        digest: String? = validDigest,
    ): String {
        val assets = asset?.let {
            val digestField = digest?.let { d -> ""","digest":"$d"""" } ?: ""
            """[{"name":"$it","browser_download_url":"${url.orEmpty()}","size":$size$digestField}]"""
        } ?: "[]"
        return """{"tag_name":"$tag","prerelease":$prerelease,"draft":$draft,"assets":$assets}"""
    }

    @Test
    fun `versions compare as numbers, not as text`() {
        assertTrue(AppVersion.parse("0.0.16")!! < AppVersion.parse("0.1.0")!!)
        assertTrue(AppVersion.parse("0.9.0")!! < AppVersion.parse("0.10.0")!!)
        assertEquals(0, AppVersion.parse("v0.1.0")!!.compareTo(AppVersion.parse("0.1.0")!!))
        assertEquals(0, AppVersion.parse("0.1")!!.compareTo(AppVersion.parse("0.1.0")!!))
    }

    @Test
    fun `a pre-release comes before the release it leads to`() {
        assertTrue(AppVersion.parse("0.1.0-alpha1")!! < AppVersion.parse("0.1.0")!!)
        assertTrue(AppVersion.parse("0.1.0-alpha1")!! < AppVersion.parse("0.1.0-alpha2")!!)
        assertTrue(AppVersion.parse("0.1.0-alpha2")!! < AppVersion.parse("0.1.0-alpha10")!!)
        assertTrue(AppVersion.parse("0.1.0-alpha10")!! < AppVersion.parse("0.1.0-beta1")!!)
        assertTrue(AppVersion.parse("0.1.0-rc1")!! < AppVersion.parse("0.1.0")!!)
        assertTrue(AppVersion.parse("0.1.0-alpha")!! < AppVersion.parse("0.1.0-alpha.1")!!)
    }

    @Test
    fun `something that is not a version is not parsed`() {
        assertNull(AppVersion.parse(""))
        assertNull(AppVersion.parse("latest"))
        assertNull(AppVersion.parse("0.x.1"))
    }

    @Test
    fun `the feed drops drafts and tags that are not versions`() {
        val releases = AppRelease.parseFeed(
            feed(
                release("v1.0.0", draft = true),
                release("nightly"),
                release("v1.1.0", asset = null),
                release("v1.2.0"),
            ),
        )
        assertEquals(listOf("v1.1.0", "v1.2.0"), releases.map { it.tag })
        assertNull(releases.first().apk)
        assertEquals("https://example.test/RexPocket-v1.2.0.apk", releases.last().apk?.url)
        assertEquals(validDigest, releases.last().apk?.sha256)
    }

    @Test
    fun `a release without an APK is never offered`() {
        val releases = AppRelease.parseFeed(feed(release("v1.1.0", asset = null), release("v1.0.0")))
        assertEquals("v1.0.0", releases.newestFor(AppVersion.parse("0.9.0")!!, Stable)?.tag)
    }

    @Test
    fun `the running build is never offered itself`() {
        val releases = AppRelease.parseFeed(feed(release("v0.0.16"), release("v0.1.0-alpha1", prerelease = true)))
        assertNull(releases.newestFor(AppVersion.parse("0.0.16")!!, Stable))
        assertNull(releases.newestFor(AppVersion.parse("0.1.0-alpha1")!!, Preview))
        // An alpha does take the stable version that follows it.
        assertEquals("v0.0.16", releases.newestFor(AppVersion.parse("0.0.9")!!, Stable)?.tag)
    }

    @Test
    fun `the stable channel never gets offered a pre-release, whatever the build is`() {
        val releases = AppRelease.parseFeed(feed(release("v0.1.0-alpha1", prerelease = true)))
        assertNull(releases.newestFor(AppVersion.parse("0.0.16")!!, Stable))
        // Not even an alpha that would rather keep following the alphas.
        assertNull(releases.newestFor(AppVersion.parse("0.0.9-alpha3")!!, Stable))
        assertEquals("v0.1.0-alpha1", releases.newestFor(AppVersion.parse("0.0.9-alpha3")!!, Preview)?.tag)
    }

    @Test
    fun `the preview channel takes the newest build, pre-release or not`() {
        val releases = AppRelease.parseFeed(
            feed(
                release("v0.2.0"),
                release("v0.3.0-alpha1", prerelease = true),
                release("v0.2.1"),
            ),
        )
        val running = AppVersion.parse("0.1.0")!!
        assertEquals("v0.2.1", releases.newestFor(running, Stable)?.tag)
        assertEquals("v0.3.0-alpha1", releases.newestFor(running, Preview)?.tag)
    }

    @Test
    fun `turning back to stable never offers an older build`() {
        val releases = AppRelease.parseFeed(feed(release("v0.1.9"), release("v0.2.0-beta1", prerelease = true)))
        assertNull(releases.newestFor(AppVersion.parse("0.2.0-alpha2")!!, Stable))
    }

    @Test
    fun `an install that never chose a channel follows the build it came from`() {
        assertEquals(UpdateChannel.Stable, defaultChannel(AppVersion.parse("0.1.0")!!))
        assertEquals(UpdateChannel.Preview, defaultChannel(AppVersion.parse("0.1.0-alpha2")!!))
        assertEquals(UpdateChannel.Preview, defaultChannel(AppVersion.parse("0.1.0-rc1")!!))
        assertEquals(UpdateChannel.Stable, defaultChannel(null))
    }

    @Test
    fun `the newest of several newer releases is the one offered`() {
        val releases = AppRelease.parseFeed(
            feed(
                release("v0.0.15"),
                release("v0.0.17"),
                release("v0.0.16"),
            ),
        )
        assertEquals("v0.0.17", releases.newestFor(AppVersion.parse("0.0.14")!!, Stable)?.tag)
    }

    @Test
    fun `rejects non-https download URLs`() {
        val releases = AppRelease.parseFeed(
            feed(
                release("v1.0.0", url = "http://example.test/RexPocket-v1.0.0.apk"),
                release("v1.1.0", url = "file:///tmp/RexPocket-v1.1.0.apk"),
                release("v1.2.0", url = "https://"),
            ),
        )
        assertTrue(releases.all { it.apk == null })
        assertFalse(isHttpsUpdateUrl("http://example.test/a.apk"))
        assertTrue(isHttpsUpdateUrl("https://github.com/leizhiyuan/rexpocket/releases/download/v1.0.0/app.apk"))
    }

    @Test
    fun `rejects unsafe APK filenames`() {
        val badNames = listOf(
            "../evil.apk",
            "sub/RexPocket.apk",
            "sub\\RexPocket.apk",
            "a..b.apk",
            ".hidden.apk",
            ".apk",
            "bad\u0000name.apk",
        )
        for (name in badNames) {
            assertFalse("expected $name to be rejected", isSafeApkName(name))
        }
        assertTrue(isSafeApkName("RexPocket-0.2.4.apk"))
        val releases = AppRelease.parseFeed(
            feed(
                release("v1.0.0", asset = "../escape.apk", url = "https://example.test/escape.apk"),
            ),
        )
        assertNull(releases.single().apk)
    }

    @Test
    fun `rejects missing or malformed sha256 digests and non-positive sizes`() {
        val releases = AppRelease.parseFeed(
            feed(
                release("v1.0.0", digest = null),
                release("v1.1.0", digest = "sha256:abc"),
                release("v1.2.0", digest = "md5:${"a".repeat(32)}"),
                release("v1.3.0", digest = "sha256:${"z".repeat(64)}"),
                release("v1.4.0", size = 0),
                release("v1.5.0", digest = "sha256:${"A".repeat(64)}"),
            ),
        )
        assertTrue(releases.dropLast(1).all { it.apk == null })
        assertEquals("sha256:${"a".repeat(64)}", releases.last().apk?.sha256)
    }
}
