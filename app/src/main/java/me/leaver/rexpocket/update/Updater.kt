package me.leaver.rexpocket.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import me.leaver.rexpocket.BuildConfig
import me.leaver.rexpocket.core.ApkIdentity
import me.leaver.rexpocket.core.ApkVerdict
import me.leaver.rexpocket.core.AppRelease
import me.leaver.rexpocket.core.AppVersion
import me.leaver.rexpocket.core.ForkRelease
import me.leaver.rexpocket.core.UpdateApk
import me.leaver.rexpocket.core.UpdateChannel
import me.leaver.rexpocket.core.defaultChannel
import me.leaver.rexpocket.core.judgeUpdateApk
import me.leaver.rexpocket.core.newestFor
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.net.addon.isUpdateAsset
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** What the app knows about a newer build, from the check through to the downloaded APK. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    /** The last check, at [checkedAt] (epoch ms), found nothing newer on the channel. */
    data class UpToDate(val checkedAt: Long) : UpdateState

    /** A newer release is published; nothing has been downloaded yet. */
    data class Available(val tag: String, val size: Long) : UpdateState

    data class Downloading(val tag: String, val received: Long, val total: Long) : UpdateState {
        val percent: Int get() = if (total <= 0) 0 else (received * 100 / total).toInt().coerceIn(0, 100)
    }

    data class Ready(val tag: String, val file: File) : UpdateState

    /** [detail] is for Diagnostics; [cause] is what the settings row says. */
    data class Failed(val detail: String, val cause: UpdateFailure = UpdateFailure.Other) : UpdateState
}

/** Why a check or a download failed, as far as the settings row tells it. */
enum class UpdateFailure {
    /** No network, or GitHub could not be reached. */
    Offline,

    /** GitHub refused for now: its limit on requests without an account (403 or 429). */
    RateLimited,

    /** The APK was not the size or the SHA-256 the feed gave. */
    Checksum,

    /** The APK is not the fork's: another package, another signer than the permanent key, or not newer. */
    Signer,
    Other,
}

/** GitHub answered [code]. */
internal class HttpStatusException(val code: Int, what: String) : IOException("$what answered HTTP $code")

/** The download is not the file the feed describes. */
internal class ChecksumException(message: String) : IOException(message)

/** The download is whole but is not an APK this app may install: see [judgeUpdateApk]. */
internal class SignerException(message: String) : IOException(message)

/** What [e] means for the person: no network, GitHub's limit, a bad download, or something else. */
internal fun updateFailure(e: IOException): UpdateFailure = when (e) {
    is HttpStatusException -> if (e.code == 403 || e.code == 429) UpdateFailure.RateLimited else UpdateFailure.Other
    is ChecksumException -> UpdateFailure.Checksum
    is SignerException -> UpdateFailure.Signer
    is java.net.UnknownHostException, is java.net.SocketException, is java.net.SocketTimeoutException,
    is javax.net.ssl.SSLException,
    -> UpdateFailure.Offline
    else -> UpdateFailure.Other
}

/** What became of a tap on Install. */
enum class InstallResult {
    /** The system installer is open on the downloaded APK. */
    Started,

    /** Android does not let this app install packages yet; the setting is open on it. */
    NeedsPermission,

    /** Nothing has been downloaded. */
    Nothing,
}

/**
 * The app's own updater, against its GitHub releases.
 *
 * It follows the update channel the settings offer: stable takes finished releases only, preview
 * takes the newest one published, pre-releases included. A build that has never chosen follows what
 * it came from - an alpha keeps the previews, a finished build the finished ones. A check only says
 * what is published - once a day when the app starts, and whenever the settings row is tapped.
 * Nothing is downloaded until it is asked for. The APK is then checked against the size and the
 * SHA-256 the feed gives, and Android is asked who signed it: only an APK of this package, signed by
 * exactly the fork's permanent key (and by the installed copy's key) and carrying a higher
 * versionCode is ever handed to Android's installer. Anything else is deleted and reported as a
 * signer problem, so the person is never offered an update the phone would refuse. The feed is the
 * fork's own ([ForkRelease.FEED]); see docs/design/signing.md for how CI publishes to it.
 */
class Updater internal constructor(
    context: Context,
    private val feed: String,
    private val runningName: String,
    private val runningCode: Long,
    private val pinnedSigner: String,
    private val inspect: (File) -> ApkIdentity?,
    private val installedSigner: () -> List<String>?,
) {
    constructor(context: Context) : this(
        context,
        ForkRelease.FEED,
        BuildConfig.VERSION_NAME,
        BuildConfig.VERSION_CODE.toLong(),
        ForkRelease.SIGNER_SHA256,
        { readApkIdentity(context.applicationContext.packageManager, it) },
        { installedSigners(context.applicationContext.packageManager, context.applicationContext.packageName) },
    )

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("rexpocket", Context.MODE_PRIVATE)
    private val dir = File(app.cacheDir, "updates")
    private val current: AppVersion? = AppVersion.parse(runningName)
    // Built at the first check or download, on its IO thread: the process's first OkHttpClient sets
    // up TLS, which the view model's constructor on the main thread should not wait for.
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** The release the last check offered, kept so that downloading it needs no second look. */
    private var offered: AppRelease? = null

    // A check that found nothing newer is remembered, so a launch that skips today's check still
    // says when the phone last looked rather than nothing.
    private val _state = MutableStateFlow<UpdateState>(storedUpToDate() ?: UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _channel = MutableStateFlow(storedChannel())
    val channel: StateFlow<UpdateChannel> = _channel.asStateFlow()

    /**
     * Takes the other channel from now on. What the last check offered was looked for on the channel
     * being left, so it is dropped rather than downloaded, and the next check runs at once.
     */
    fun setChannel(next: UpdateChannel) {
        if (_channel.value == next) return
        prefs.edit().putString(KEY_CHANNEL, next.name).remove(KEY_CHECKED_AT).apply()
        _channel.value = next
        offered = null
        _state.value = UpdateState.Idle
        Diagnostics.event(TAG, "channel ${next.name}")
    }

    /**
     * Looks for a newer release. A check that is not [force] is skipped when one already ran today,
     * so starting the app often does not hammer the feed; the settings row always asks.
     */
    suspend fun check(force: Boolean = false) = withContext(Dispatchers.IO) {
        val running = current
        if (running == null) {
            Diagnostics.event(TAG, "running version is not a version: $runningName")
            _state.value = UpdateState.Failed("unreadable version")
            return@withContext
        }
        // Something is already offered or on its way: the tap on it is next, not another check.
        when (_state.value) {
            is UpdateState.Available, is UpdateState.Downloading, is UpdateState.Ready -> return@withContext
            else -> Unit
        }
        if (!force && checkedToday()) return@withContext

        _state.value = UpdateState.Checking
        val release = try {
            get(feed).use { answer ->
                if (!answer.isSuccessful) throw HttpStatusException(answer.code, "releases")
                AppRelease.parseFeed(answer.body?.string().orEmpty(), ::isUpdateAsset).newestFor(running, _channel.value)
            }
        } catch (e: IOException) {
            // Offline or GitHub is down: nothing to say while it is only the app starting up.
            Diagnostics.event(TAG, "check failed: ${e.javaClass.simpleName}: ${e.message}")
            _state.value = UpdateState.Failed(e.message ?: "unreachable", updateFailure(e))
            return@withContext
        }
        val now = System.currentTimeMillis()
        remember(now)
        val apk = release?.apk
        if (release == null || apk == null) {
            Diagnostics.event(TAG, "no build newer than ${running} on ${_channel.value.name}")
            prefs.edit().putLong(KEY_UP_TO_DATE_AT, now).apply()
            _state.value = UpdateState.UpToDate(now)
            return@withContext
        }
        Diagnostics.event(TAG, "found ${release.tag} (${apk.size} bytes) on ${_channel.value.name}")
        offered = release
        _state.value = UpdateState.Available(release.tag, apk.size)
    }

    /** Downloads the release the last check offered; the settings row and the prompt both call it. */
    suspend fun download() = withContext(Dispatchers.IO) {
        val release = offered ?: return@withContext
        if (_state.value is UpdateState.Downloading || _state.value is UpdateState.Ready) return@withContext
        val apk = release.apk ?: return@withContext
        download(release, apk)
    }

    /** Opens the system installer on the downloaded APK, asking for the permission it needs first. */
    fun install(): InstallResult {
        val ready = _state.value as? UpdateState.Ready ?: return InstallResult.Nothing
        if (!app.packageManager.canRequestPackageInstalls()) {
            val setting = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(setting)
            return InstallResult.NeedsPermission
        }
        return try {
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", ready.file)
            val install = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, APK_MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(install)
            Diagnostics.event(TAG, "installer opened on ${ready.file.name}")
            InstallResult.Started
        } catch (e: RuntimeException) {
            Diagnostics.event(TAG, "installer refused: ${e.message}")
            InstallResult.Nothing
        }
    }

    private suspend fun download(release: AppRelease, apk: UpdateApk) {
        _state.value = UpdateState.Downloading(release.tag, 0, apk.size)
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val part = File(dir, "${apk.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        try {
            get(apk.url).use { response ->
                if (!response.isSuccessful) throw HttpStatusException(response.code, "download")
                val body = response.body ?: throw IOException("download has no body")
                val total = body.contentLength().takeIf { it > 0 } ?: apk.size
                part.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            received += read
                            _state.value = UpdateState.Downloading(release.tag, received, total)
                        }
                    }
                }
            }
            if (apk.size > 0 && received != apk.size) throw ChecksumException("got $received of ${apk.size} bytes")
            val wanted = apk.sha256?.removePrefix("sha256:")?.lowercase()
            if (wanted != null && digest.digest().joinToString("") { "%02x".format(it) } != wanted) {
                throw ChecksumException("checksum does not match")
            }
            val file = File(dir, apk.name)
            if (!part.renameTo(file)) throw IOException("cannot keep the download")
            // Only after the download is whole: who signed it, and is it an update Android will take.
            val verdict = verdictFor(file)
            if (verdict != ApkVerdict.Accepted) {
                file.delete()
                throw SignerException("${release.tag} refused: $verdict")
            }
            Diagnostics.event(TAG, "downloaded ${release.tag} to ${file.name}")
            _state.value = UpdateState.Ready(release.tag, file)
        } catch (e: CancellationException) {
            // The channel was switched away from this build, or the app is going: nothing is kept.
            part.delete()
            Diagnostics.event(TAG, "download of ${release.tag} cancelled")
            if ((_state.value as? UpdateState.Downloading)?.tag == release.tag) _state.value = UpdateState.Idle
            throw e
        } catch (e: IOException) {
            part.delete()
            Diagnostics.event(TAG, "download failed: ${e.javaClass.simpleName}: ${e.message}")
            _state.value = UpdateState.Failed(e.message ?: "download failed", updateFailure(e))
        }
    }

    /** Whether Android's reading of [file] says it is an update this app may install. */
    private fun verdictFor(file: File): ApkVerdict {
        val identity = inspect(file) ?: return ApkVerdict.WrongSigner
        return judgeUpdateApk(identity, app.packageName, pinnedSigner, installedSigner(), runningCode)
    }

    private fun get(url: String): okhttp3.Response =
        client.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute()

    private fun checkedToday(): Boolean =
        System.currentTimeMillis() - prefs.getLong(KEY_CHECKED_AT, 0L) < CHECK_INTERVAL_MS

    /** The channel picked last time; a build that has never had one follows what it came from. */
    private fun storedChannel(): UpdateChannel {
        val stored = prefs.getString(KEY_CHANNEL, null)
        return UpdateChannel.entries.firstOrNull { it.name == stored } ?: defaultChannel(current)
    }

    private fun remember(now: Long) {
        prefs.edit().putLong(KEY_CHECKED_AT, now).apply()
    }

    /**
     * The last check's "nothing newer", while it is the last check there was: one that found a build,
     * failed to remember, or was on the other channel (switching drops the check's time) says nothing.
     */
    private fun storedUpToDate(): UpdateState.UpToDate? {
        val at = prefs.getLong(KEY_UP_TO_DATE_AT, 0L)
        return if (at > 0L && at == prefs.getLong(KEY_CHECKED_AT, 0L)) UpdateState.UpToDate(at) else null
    }

    private companion object {
        const val TAG = "Update"
        const val APK_MIME = "application/vnd.android.package-archive"
        const val USER_AGENT = "RexPocket"
        const val KEY_CHECKED_AT = "update.checkedAt"
        const val KEY_UP_TO_DATE_AT = "update.upToDateAt"
        const val KEY_CHANNEL = "update.channel"
        const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
    }
}
