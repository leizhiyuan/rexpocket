package me.leaver.rexpocket.update

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import me.leaver.rexpocket.core.ApkIdentity
import me.leaver.rexpocket.core.certificateSha256
import java.io.File

/**
 * What Android itself says about an APK file: its package, versionCode and signing certificates.
 * Asking for the signatures makes the platform verify the APK's signature block, so a tampered file
 * reads as nothing at all; null means the file could not be read or verified.
 */
@Suppress("DEPRECATION")
internal fun readApkIdentity(pm: PackageManager, apk: File): ApkIdentity? {
    val info = pm.getPackageArchiveInfo(apk.path, signatureFlags()) ?: return null
    return info.identity()
}

/** The certificates of the installed [packageName], or null when it is not installed. */
@Suppress("DEPRECATION")
internal fun installedSigners(pm: PackageManager, packageName: String): List<String>? =
    try {
        pm.getPackageInfo(packageName, signatureFlags()).identity().signerSha256
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

@Suppress("DEPRECATION")
private fun signatureFlags(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

@Suppress("DEPRECATION")
private fun PackageInfo.identity(): ApkIdentity {
    val signers: List<Signature> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            signatures?.toList().orEmpty()
        }
    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()
    return ApkIdentity(packageName.orEmpty(), code, signers.map { certificateSha256(it.toByteArray()) })
}
