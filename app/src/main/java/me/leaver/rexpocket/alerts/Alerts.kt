package me.leaver.rexpocket.alerts

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.content.pm.PackageManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import me.leaver.rexpocket.MainActivity
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.AlertTokens

// Background alerts: a quiet notification that keeps the app connected while it is away, and a
// loud one when a program in a pane needs the person.

/** The pane an alert opens. */
data class AlertTarget(val hostId: String, val sessionId: String, val blockId: String)

/** One alert, already in the person's words. */
data class Alert(val target: AlertTarget, val title: String, val text: String, val host: String)

object Alerts {
    /**
     * Whether alerts are on, for the whole process: the watch notification's Stop turns them off
     * from outside any screen, and the screens follow.
     */
    val enabled = MutableStateFlow(false)

    private val tokens = AlertTokens<AlertTarget>()
    // All notification changes and intent consumption run on the main dispatcher.
    private val posted = mutableMapOf<String, AlertTarget>()

    /** Notifications are on for the app, and on Android 13 and later the person has allowed them. */
    fun allowed(context: Context): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return granted && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** True when Android is not throttling background CPU and network for battery saving. */
    fun batteryUnrestricted(context: Context): Boolean {
        val power = context.getSystemService(PowerManager::class.java) ?: return true
        return power.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Prompts the system to exempt RexPocket from battery optimization so OEM freezers do not
     * sever background alert connections, falling back to system battery/app settings.
     */
    @SuppressLint("BatteryLife")
    fun requestBatteryUnrestricted(context: Context): Boolean {
        val packageUri = Uri.fromParts("package", context.packageName, null)
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(packageUri),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(packageUri),
        )
        return candidates.any { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }.isSuccess
        }
    }

    /** Starts watching [host]; called while the app is on screen, which is when Android allows it. */
    fun watch(context: Context, host: String) {
        ContextCompat.startForegroundService(context, Intent(context, WatchService::class.java).putExtra(EXTRA_HOST, host))
    }

    // Stop only this background interval. The next app switch gets its own timer.
    internal val stopKeepAlive = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    fun keepConnected(context: Context, minutes: Int) {
        ContextCompat.startForegroundService(context, Intent(context, WatchService::class.java).putExtra(EXTRA_MINUTES, minutes))
    }

    fun unwatch(context: Context) {
        context.stopService(Intent(context, WatchService::class.java))
    }

    fun raise(context: Context, alert: Alert) {
        // Notifications can be turned off in system settings while alerts are on; then there is no one to tell.
        if (!allowed(context)) return
        channels(context)
        tokens.revokeWhere { it.hostId == alert.target.hostId && it.blockId == alert.target.blockId }
        val token = tokens.issue(alert.target)
        val open = Intent(context, MainActivity::class.java)
            .setData(Uri.Builder().scheme(SCHEME).authority("open").appendPath(token).build())
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val tap = PendingIntent.getActivity(context, token.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_notifications)
            .setContentTitle(alert.title)
            .setContentText(alert.text)
            .setSubText(alert.host)
            .setStyle(NotificationCompat.BigTextStyle().bigText(alert.text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        ) {
            val tag = notificationTag(alert.target.hostId, alert.target.blockId)
            NotificationManagerCompat.from(context).notify(tag, ATTENTION_ID, notification)
            posted[tag] = alert.target
        }
    }

    /** The pane no longer waits, or the person went to it: its alert has said what it had to. */
    fun settle(context: Context, hostId: String, blockId: String) {
        val tag = notificationTag(hostId, blockId)
        tokens.revokeWhere { it.hostId == hostId && it.blockId == blockId }
        posted.remove(tag)
        NotificationManagerCompat.from(context).cancel(tag, ATTENTION_ID)
    }

    fun clearHost(context: Context, hostId: String) {
        posted.values.filter { it.hostId == hostId }.toList().forEach { settle(context, hostId, it.blockId) }
        tokens.revokeWhere { it.hostId == hostId }
    }

    fun clearAll(context: Context) {
        posted.values.toList().forEach { settle(context, it.hostId, it.blockId) }
        tokens.revokeWhere { true }
    }

    private fun notificationTag(hostId: String, blockId: String): String = "$hostId/$blockId"

    /** The pane an alert's intent names, once; null for anything this process did not issue. */
    fun consume(intent: Intent?): AlertTarget? {
        val uri = intent?.data ?: return null
        if (uri.scheme != SCHEME || uri.authority != "open" || uri.pathSegments.size != 1) return null
        return tokens.consume(uri.lastPathSegment)
    }

    internal fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_WATCH, context.getString(R.string.alerts_channel_watch), NotificationManager.IMPORTANCE_MIN)
                .apply {
                    description = context.getString(R.string.alerts_channel_watch_body)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ATTENTION, context.getString(R.string.alerts_channel_attention), NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    description = context.getString(R.string.alerts_channel_attention_body)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
        )
    }

    internal const val CHANNEL_WATCH = "watch"
    internal const val CHANNEL_ATTENTION = "attention"
    internal const val EXTRA_MINUTES = "minutes"
    internal const val ACTION_END_HOLD = "me.leaver.rexpocket.alerts.END_HOLD"
    internal const val EXTRA_HOST = "host"
    internal const val ACTION_STOP = "me.leaver.rexpocket.alerts.STOP"
    private const val ATTENTION_ID = 2
    private const val SCHEME = "rexpocket-alert"
}

internal sealed interface WatchMode {
    data class BackgroundAlerts(val host: String) : WatchMode
    data class KeepConnected(val minutes: Int) : WatchMode

    companion object {
        fun fromIntent(intent: Intent?): WatchMode {
            val minutes = intent?.getIntExtra(Alerts.EXTRA_MINUTES, 0) ?: 0
            return if (minutes > 0) KeepConnected(minutes)
            else BackgroundAlerts(intent?.getStringExtra(Alerts.EXTRA_HOST).orEmpty())
        }
    }
}

/**
 * Holds the app in the foreground while it is away, so its connection - and the tailnet node it
 * runs over - stay up and Rex's status events keep arriving. It watches nothing itself: the
 * connection the screens already have does, and this only keeps it alive. It ends with the task.
 */
class WatchService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Alerts.ACTION_STOP) {
            Alerts.enabled.value = false
            Alerts.stopKeepAlive.tryEmit(Unit)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == Alerts.ACTION_END_HOLD) {
            Alerts.stopKeepAlive.tryEmit(Unit)
            if (!Alerts.enabled.value) stopSelf()
            return START_NOT_STICKY
        }
        Alerts.channels(this)
        val (stopAction, title, text) = when (val mode = WatchMode.fromIntent(intent)) {
            is WatchMode.KeepConnected -> Triple(
                Alerts.ACTION_END_HOLD,
                getString(R.string.keep_connected),
                getString(R.string.keep_connected_notification, mode.minutes),
            )
            is WatchMode.BackgroundAlerts -> Triple(
                Alerts.ACTION_STOP,
                getString(R.string.alerts_title),
                getString(R.string.alerts_watching, mode.host),
            )
        }
        val stop = PendingIntent.getService(
            this, 0, Intent(this, WatchService::class.java).setAction(stopAction), PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, Alerts.CHANNEL_WATCH)
            .setSmallIcon(R.drawable.ic_notifications)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .addAction(0, getString(R.string.alerts_stop), stop)
            .build()
        ServiceCompat.startForeground(this, WATCH_ID, notification, foregroundType())
        // Killed for memory, the connection is gone with the process; the app restarts it, not this.
        return START_NOT_STICKY
    }

    // Keeping a remote terminal connection open fits none of the platform's named types; the app is
    // installed from its releases, not a store, so the special-use type says what it is instead.
    private fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

    private companion object {
        const val WATCH_ID = 1
    }
}
