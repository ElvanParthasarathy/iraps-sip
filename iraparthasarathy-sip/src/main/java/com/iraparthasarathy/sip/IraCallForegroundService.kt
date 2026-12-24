package com.iraparthasarathy.sip

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Keeps microphone capture and UDP sockets alive when screen turns off or user switches apps.
 */
class IraCallForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_HOLD -> {
                onToggleHold?.invoke()
                return START_STICKY
            }
            ACTION_TOGGLE_RECORD -> {
                onToggleRecord?.invoke()
                return START_STICKY
            }
        }
        ensureChannel()
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "BSNL SIP Call Active"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Call in progress"
        val hostActivity = intent?.getStringExtra(EXTRA_HOST_ACTIVITY)
        val smallIconRes = intent?.getIntExtra(EXTRA_SMALL_ICON, 0) ?: 0
        val showActions = intent?.getBooleanExtra(EXTRA_CONNECTED, false) ?: false
        val onHold = intent?.getBooleanExtra(EXTRA_ON_HOLD, false) ?: false
        val recording = intent?.getBooleanExtra(EXTRA_RECORDING, false) ?: false
        val notification = buildNotification(title, text, hostActivity, smallIconRes, showActions, onHold, recording)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        return START_STICKY
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Active SIP Call",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        hostActivity: String?,
        smallIconRes: Int,
        showCallActions: Boolean,
        onHold: Boolean,
        recording: Boolean
    ): Notification {
        val openIntent: Intent? = try {
            if (!hostActivity.isNullOrBlank()) {
                Intent().setClassName(this, hostActivity).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            } else {
                packageManager.getLaunchIntentForPackage(packageName)?.apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            }
        } catch (_: Exception) {
            packageManager.getLaunchIntentForPackage(packageName)
        }
        val pi = openIntent?.let {
            PendingIntent.getActivity(
                this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }
        val resolvedIcon = if (smallIconRes != 0) smallIconRes else android.R.drawable.sym_call_outgoing
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(resolvedIcon)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .apply { if (pi != null) setContentIntent(pi) }

        if (showCallActions) {
            val holdPi = PendingIntent.getService(
                this, 1,
                Intent(this, IraCallForegroundService::class.java).setAction(ACTION_TOGGLE_HOLD),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val recPi = PendingIntent.getService(
                this, 2,
                Intent(this, IraCallForegroundService::class.java).setAction(ACTION_TOGGLE_RECORD),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                if (onHold) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (onHold) "Unhold" else "Hold",
                holdPi
            )
            builder.addAction(
                android.R.drawable.ic_btn_speak_now,
                if (recording) "Stop Rec" else "Record",
                recPi
            )
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "ira_sip_active_call"
        private const val NOTIF_ID = 9001
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_HOST_ACTIVITY = "host_activity"
        private const val EXTRA_SMALL_ICON = "small_icon"
        private const val EXTRA_CONNECTED = "connected"
        private const val EXTRA_ON_HOLD = "on_hold"
        private const val EXTRA_RECORDING = "recording"
        private const val ACTION_STOP = "com.iraparthasarathy.sip.STOP_CALL_SVC"
        private const val ACTION_TOGGLE_HOLD = "com.iraparthasarathy.sip.TOGGLE_HOLD"
        private const val ACTION_TOGGLE_RECORD = "com.iraparthasarathy.sip.TOGGLE_RECORD"

        @Volatile var onToggleHold: (() -> Unit)? = null
        @Volatile var onToggleRecord: (() -> Unit)? = null

        fun start(
            context: Context,
            title: String,
            text: String,
            hostActivityClassName: String?,
            smallIconResId: Int = 0,
            connected: Boolean = false,
            onHold: Boolean = false,
            recording: Boolean = false
        ) {
            val i = Intent(context, IraCallForegroundService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_HOST_ACTIVITY, hostActivityClassName)
                .putExtra(EXTRA_SMALL_ICON, smallIconResId)
                .putExtra(EXTRA_CONNECTED, connected)
                .putExtra(EXTRA_ON_HOLD, onHold)
                .putExtra(EXTRA_RECORDING, recording)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            val i = Intent(context, IraCallForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(i)
        }
    }
}
