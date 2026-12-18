package me.leaver.rexpocket.ui

import android.app.Application
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale

/** Remote opens may use only the resumed, unlocked app, never a background service's context. */
internal class AndroidClientOpen(private val app: Application) {
    /** The only downloaded files the provider exposes; other cache and private files stay private. */
    val directory = File(app.cacheDir, "rex-open")
    private var activity = WeakReference<ComponentActivity>(null)
    private var unlocked: () -> Boolean = { false }

    fun resumed(next: ComponentActivity, isUnlocked: () -> Boolean) {
        activity = WeakReference(next)
        unlocked = isUnlocked
    }

    fun paused(previous: ComponentActivity) {
        if (activity.get() !== previous) return
        activity.clear()
        unlocked = { false }
    }

    /** Refuse remote work before downloading; dispatch still checks the foreground again. */
    suspend fun checkCanOpen() {
        withContext(Dispatchers.Main.immediate) {
            requireForeground()
        }
    }

    suspend fun openUrl(url: String) = withContext(Dispatchers.Main.immediate) {
        val uri = Uri.parse(url)
        when (uri.scheme?.lowercase(Locale.ROOT)) {
            "http", "https", "mailto" -> Unit
            else -> throw SecurityException("This URL scheme cannot be opened on the phone")
        }
        launch(Intent(Intent.ACTION_VIEW, uri))
    }

    suspend fun openFile(file: File) = withContext(Dispatchers.Main.immediate) {
        val root = directory.canonicalFile
        val target = file.canonicalFile
        if (!target.path.startsWith(root.path + File.separator) || !target.isFile) {
            throw SecurityException("Only downloaded files can be opened on the phone")
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", target)
        val extension = target.extension.lowercase(Locale.ROOT)
        val mime = when (extension) {
            "html", "htm" -> "text/html"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        }
        launch(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(target.name, uri)
        })
    }

    private fun requireForeground(): ComponentActivity {
        val foreground = activity.get()
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val power = app.getSystemService(PowerManager::class.java)
        if (foreground == null || !foreground.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            foreground.isFinishing || foreground.isDestroyed || !unlocked() ||
            keyguard?.isKeyguardLocked != false || keyguard?.isDeviceLocked != false || power?.isInteractive != true
        ) {
            throw SecurityException("Open requires RexPocket in the foreground with the phone and app unlocked")
        }
        return foreground
    }

    private fun launch(intent: Intent) {
        val foreground = requireForeground()
        try {
            foreground.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw SecurityException("No app is installed to open this URL or file", e)
        }
    }
}
