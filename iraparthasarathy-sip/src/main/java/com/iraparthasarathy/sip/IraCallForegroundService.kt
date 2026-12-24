package com.iraparthasarathy.sip

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps microphone capture and UDP sockets alive ONLY during active calls when screen turns off
 * or user switches apps. Idle SIP registration uses a regular quiet notification via
 * [notifyReady] so Android 14/15/16 never throws SecurityException for starting a
 * `microphone` foreground service from the background.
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
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_RECORD -> {
                onToggleRecord?.invoke()
                return START_NOT_STICKY
            }
        }
        ensureChannel(this, CHANNEL_ID, "Active SIP Call")
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "BSNL SIP Call Active"
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Call in progress"
        val hostActivity = intent?.getStringExtra(EXTRA_HOST_ACTIVITY)
        val smallIconRes = intent?.getIntExtra(EXTRA_SMALL_ICON, 0) ?: 0
        val showActions = intent?.getBooleanExtra(EXTRA_CONNECTED, false) ?: false
        val onHold = intent?.getBooleanExtra(EXTRA_ON_HOLD, false) ?: false
        val recording = intent?.getBooleanExtra(EXTRA_RECORDING, false) ?: false
        val notification = buildNotification(this, CHANNEL_ID, title, text, hostActivity, smallIconRes, showActions, onHold, recording)

        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasMicPerm) {
                    Log.w(TAG, "RECORD_AUDIO not granted; skipping microphone FGS")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            // Android 14/15/16 throws SecurityException or ForegroundServiceStartNotAllowedException
            // when a microphone FGS is started outside an eligible foreground/telecom state.
            Log.w(TAG, "startForeground(microphone) blocked safely: ${e.message}")
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(READY_NOTIF_ID, notification)
            } catch (_: Exception) {}
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        private const val TAG = "IraCallFgs"
        private const val CHANNEL_ID = "ira_sip_active_call"
        private const val READY_CHANNEL_ID = "ira_sip_ready"
        private const val NOTIF_ID = 9001
        private const val READY_NOTIF_ID = 9005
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

        private fun ensureChannel(context: Context, id: String, name: String) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(id) == null) {
                    val ch = NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW).apply {
                        setShowBadge(false)
                    }
                    nm.createNotificationChannel(ch)
                }
            } catch (_: Exception) {}
        }

        private fun buildNotification(
            context: Context,
            channelId: String,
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
                    Intent().setClassName(context, hostActivity).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                } else {
                    context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                }
            } catch (_: Exception) {
                context.packageManager.getLaunchIntentForPackage(context.packageName)
            }
            val pi = openIntent?.let {
                PendingIntent.getActivity(
                    context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }
            val resolvedIcon = if (smallIconRes != 0) smallIconRes else android.R.drawable.sym_call_outgoing
            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(resolvedIcon)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setSilent(true)
                .apply { if (pi != null) setContentIntent(pi) }

            if (showCallActions) {
                val holdPi = PendingIntent.getService(
                    context, 1,
                    Intent(context, IraCallForegroundService::class.java).setAction(ACTION_TOGGLE_HOLD),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val recPi = PendingIntent.getService(
                    context, 2,
                    Intent(context, IraCallForegroundService::class.java).setAction(ACTION_TOGGLE_RECORD),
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

        /** Safe quiet notification for idle SIP registration (never triggers microphone FGS). */
        fun notifyReady(
            context: Context,
            title: String,
            text: String,
            hostActivityClassName: String?,
            smallIconResId: Int = 0
        ) {
            try {
                ensureChannel(context, READY_CHANNEL_ID, "BSNL Line Ready")
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val n = buildNotification(
                    context, READY_CHANNEL_ID, title, text,
                    hostActivityClassName, smallIconResId,
                    showCallActions = false, onHold = false, recording = false
                )
                nm.notify(READY_NOTIF_ID, n)
            } catch (_: Exception) {}
        }

        fun dismissReady(context: Context) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(READY_NOTIF_ID)
            } catch (_: Exception) {}
        }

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
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cannot start call FGS: ${e.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, IraCallForegroundService::class.java))
            } catch (_: Exception) {}
        }
    }
}
