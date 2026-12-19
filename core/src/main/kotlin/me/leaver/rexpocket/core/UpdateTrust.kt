package me.leaver.rexpocket.core

import java.security.MessageDigest

/**
 * Where this fork's builds are published, and the one key they are signed with. The CI workflow
 * (`android-apk`) publishes every green build of the working branch as a GitHub pre-release and every
 * `v<major>.<minor>.<patch>` tag as a finished release, all signed with the permanent signer in
 * docs/design/signing.md. Android refuses an update signed by another key, and the updater refuses
 * it first, so the person is never offered something the phone would reject.
 */
object ForkRelease {
    const val REPOSITORY = "bauchdj/rexpocket"

    /**
     * The newest releases, drafts included only for the token that owns them (the app has none).
     * Previews are pruned to the newest ten, so a finished release stays within this page.
     */
    const val FEED = "https://api.github.com/repos/$REPOSITORY/releases?per_page=30"

    const val RELEASES_PAGE = "https://github.com/$REPOSITORY/releases"

    /** SHA-256 of the permanent signing certificate, lower-case hex; see docs/design/signing.md. */
    const val SIGNER_SHA256 = "d98c73b238e128b33cb876828a8fa5bd2d73894bd7d644c78d34abc78655c5bb"
}

/** What an APK says about itself once Android has verified its signature. */
data class ApkIdentity(
    val packageName: String,
    val versionCode: Long,
    /** SHA-256 of each certificate the APK is signed with, lower-case hex. */
    val signerSha256: List<String>,
)

/** Why a downloaded update was kept or refused. Only [Accepted] may reach the installer. */
enum class ApkVerdict {
    Accepted,

    /** Not the app (or add-on) the update is for. */
    WrongPackage,

    /** Not signed by exactly the permanent signer. */
    WrongSigner,

    /** Signed by the permanent signer, but the installed copy is not: Android would refuse it. */
    InstalledSignerDiffers,

    /** Not a higher versionCode than the running app, which Android would not take as an update. */
    NotNewer,
}

/** Lower-case hex of SHA-256 over [certificate], the form [ApkIdentity.signerSha256] holds. */
fun certificateSha256(certificate: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }

private fun normalizedFingerprint(text: String): String = text.replace(":", "").lowercase()

/**
 * Whether the downloaded [apk] may be offered to the installer: the right package, signed by exactly
 * the [pinnedSha256] certificate, and - when the app is already installed - by the same signer as
 * the installed copy ([installedSignerSha256], null when it is not installed). With [newerThan] set
 * it must also carry a higher versionCode than the running app. Signer problems are reported before
 * version ones, so a wrong key is never hidden behind a version complaint.
 */
fun judgeUpdateApk(
    apk: ApkIdentity,
    packageName: String,
    pinnedSha256: String,
    installedSignerSha256: List<String>?,
    newerThan: Long?,
): ApkVerdict {
    if (apk.packageName != packageName) return ApkVerdict.WrongPackage
    val pinned = normalizedFingerprint(pinnedSha256)
    val signers = apk.signerSha256.map(::normalizedFingerprint)
    if (signers != listOf(pinned)) return ApkVerdict.WrongSigner
    if (installedSignerSha256 != null && installedSignerSha256.map(::normalizedFingerprint) != signers) {
        return ApkVerdict.InstalledSignerDiffers
    }
    if (newerThan != null && apk.versionCode <= newerThan) return ApkVerdict.NotNewer
    return ApkVerdict.Accepted
}
