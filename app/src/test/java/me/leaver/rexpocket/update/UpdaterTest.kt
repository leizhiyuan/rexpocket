package me.leaver.rexpocket.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.leaver.rexpocket.core.ApkIdentity
import me.leaver.rexpocket.core.ForkRelease
import me.leaver.rexpocket.core.UpdateChannel
import me.leaver.rexpocket.net.addon.isUpdateAsset
import org.robolectric.shadow.api.Shadow
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSigningInfo
import me.leaver.rexpocket.core.certificateSha256
import org.junit.Assert.assertNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * The updater against a fake of the fork's GitHub feed: which release each channel is offered, and
 * that a download whose signer is not the permanent key never reaches the installer.
 */
@RunWith(AndroidJUnit4::class)
class UpdaterTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val signer = ForkRelease.SIGNER_SHA256
    private val other = "11".repeat(32)
    private val apkBytes = ByteArray(200_000) { (it * 31).toByte() }
    private val server = MockWebServer()
    private val requested = mutableListOf<String>()
    private var served = apkBytes

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun release(tag: String, prerelease: Boolean, assets: List<String>): String {
        val files = assets.joinToString(",", "[", "]") { name ->
            """{"name":"$name","size":${apkBytes.size},"digest":"sha256:${sha256(apkBytes)}",
                "browser_download_url":"${server.url("/download/$tag/$name")}"}"""
        }
        return """{"tag_name":"$tag","draft":false,"prerelease":$prerelease,"assets":$files}"""
    }

    // The debug APK is listed first on purpose: the updater must never take it. This source set builds
    // for the default and the embedded-Netbird variant, so the asset wanted is whatever the variant's
    // own predicate picks: rexpocket.apk, or rexpocket-netbird.apk.
    private val assets = listOf("rexpocket-debug.apk", "rexpocket.apk", "rexpocket-netbird.apk", "rexpocket-netbird-addon.apk")
    private val wanted = assets.first(::isUpdateAsset)

    @Before
    fun serve() {
        server.start()
        val feed = listOf(
            release("v0.1.5-preview.13", true, assets),
            release("v0.1.4-preview.12", true, assets),
            release("v0.1.4", false, assets),
        ).joinToString(",", "[", "]")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested += request.path.orEmpty()
                return if (request.path == "/releases") MockResponse().setBody(feed)
                else MockResponse().setBody(okio.Buffer().write(served))
            }
        }
    }

    @After
    fun stop() = server.shutdown()

    private fun updater(
        name: String = "0.1.4-preview.10",
        code: Long = 1010,
        identity: ApkIdentity? = ApkIdentity(context.packageName, 1013, listOf(signer)),
        installed: List<String>? = listOf(signer),
    ) = Updater(context, server.url("/releases").toString(), name, code, signer, { identity }, { installed })

    private fun cached(): List<String> = File(context.cacheDir, "updates").listFiles().orEmpty().map { it.name }

    @Test
    fun aPreviewBuildOnPreviewIsOfferedTheNewestPreviewAndItsAppApk() = runBlocking {
        val updater = updater()
        assertEquals(UpdateChannel.Preview, updater.channel.value)
        updater.check(force = true)
        assertEquals(UpdateState.Available("v0.1.5-preview.13", apkBytes.size.toLong()), updater.state.value)
        updater.download()
        assertTrue(updater.state.value.toString(), updater.state.value is UpdateState.Ready)
        assertEquals(listOf("/releases", "/download/v0.1.5-preview.13/$wanted"), requested)
        assertEquals(listOf(wanted), cached())
    }

    @Test
    fun theStableChannelIsOfferedOnlyTheFinishedRelease() = runBlocking {
        val updater = updater()
        updater.setChannel(UpdateChannel.Stable)
        updater.check(force = true)
        assertEquals(UpdateState.Available("v0.1.4", apkBytes.size.toLong()), updater.state.value)
        // A finished build on stable has nothing newer: the previews are above it but not for it.
        val finished = updater(name = "0.1.4", code = 1020)
        finished.setChannel(UpdateChannel.Stable)
        finished.check(force = true)
        assertTrue(finished.state.value is UpdateState.UpToDate)
    }

    @Test
    fun aBuildThatNeverChoseFollowsWhereItCameFrom() {
        assertEquals(UpdateChannel.Stable, updater(name = "0.1.4").channel.value)
        assertEquals(UpdateChannel.Preview, updater(name = "0.1.4-preview.1").channel.value)
    }

    @Test
    fun anApkSignedByAnotherKeyIsDeletedAndNeverReady() = runBlocking {
        val updater = updater(identity = ApkIdentity(context.packageName, 1013, listOf(other)))
        updater.check(force = true)
        updater.download()
        val state = updater.state.value
        assertTrue(state.toString(), state is UpdateState.Failed && state.cause == UpdateFailure.Signer)
        assertEquals(emptyList<String>(), cached())
        assertEquals(InstallResult.Nothing, updater.install())
    }

    @Test
    fun anApkAndroidCannotReadOrVerifyIsRefusedToo() = runBlocking {
        val updater = updater(identity = null)
        updater.check(force = true)
        updater.download()
        assertEquals(UpdateFailure.Signer, (updater.state.value as UpdateState.Failed).cause)
        assertEquals(emptyList<String>(), cached())
    }

    @Test
    fun anApkTheInstalledCopyIsSignedDifferentlyFromIsRefused() = runBlocking {
        val updater = updater(installed = listOf(other))
        updater.check(force = true)
        updater.download()
        assertEquals(UpdateFailure.Signer, (updater.state.value as UpdateState.Failed).cause)
        assertEquals(emptyList<String>(), cached())
    }

    @Test
    fun anApkThatIsNotANewerVersionCodeIsRefused() = runBlocking {
        val updater = updater(identity = ApkIdentity(context.packageName, 1010, listOf(signer)))
        updater.check(force = true)
        updater.download()
        assertEquals(UpdateFailure.Signer, (updater.state.value as UpdateState.Failed).cause)
    }

    @Test
    fun aDownloadThatIsNotTheFeedsFileFailsTheChecksumBeforeAnySignerLook() = runBlocking {
        served = ByteArray(apkBytes.size) { 7 }
        var inspected = false
        val updater = Updater(context, server.url("/releases").toString(), "0.1.4-preview.10", 1010, signer, { inspected = true; null }, { null })
        updater.check(force = true)
        updater.download()
        assertEquals(UpdateFailure.Checksum, (updater.state.value as UpdateState.Failed).cause)
        assertFalse(inspected)
        assertEquals(emptyList<String>(), cached())
    }

    @Test
    fun theVariantsAssetIsNeverTheDebugBuild() {
        assertFalse(isUpdateAsset("rexpocket-debug.apk"))
        assertFalse(isUpdateAsset("rexpocket-netbird-addon.apk"))
    }

    @Test
    fun aFileThatIsNotAnApkReadsAsNothing() {
        val junk = File(context.cacheDir, "junk.apk").apply { writeBytes(ByteArray(4096) { 3 }) }
        assertNull(readApkIdentity(context.packageManager, junk))
    }

    @Test
    @Suppress("DEPRECATION")
    fun theInstalledSignersAreTheFingerprintsOfTheInstalledCertificates() {
        val cert = byteArrayOf(1, 2, 3, 4)
        val info = android.content.pm.PackageInfo().apply {
            packageName = "me.leaver.rexpocket.fake"
            signatures = arrayOf(android.content.pm.Signature(cert))
            signingInfo = Shadow.newInstanceOf(android.content.pm.SigningInfo::class.java).also {
                Shadow.extract<ShadowSigningInfo>(it).setSignatures(arrayOf(android.content.pm.Signature(cert)))
            }
        }
        shadowOf(context.packageManager).installPackage(info)
        assertEquals(listOf(certificateSha256(cert)), installedSigners(context.packageManager, "me.leaver.rexpocket.fake"))
        assertNull(installedSigners(context.packageManager, "not.installed"))
    }
}
