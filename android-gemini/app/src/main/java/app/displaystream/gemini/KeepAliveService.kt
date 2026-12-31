package app.displaystream.gemini

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/** Foreground service: keeps the glasses session alive with the phone locked, and listens for the glasses launcher. */
class KeepAliveService : Service() {
    private var listener: LaunchListener? = null
    private var listenerCode = ""

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("gg", "Gemini Glasses", NotificationManager.IMPORTANCE_LOW))
        val code = launcherCode(this)
        val n = Notification.Builder(this, "gg")
            .setContentTitle("Gemini Glasses running")
            .setContentText(if (code.isNotEmpty()) "Waiting for the glasses launcher" else "Connected to your glasses")
            .setSmallIcon(R.drawable.ic_tile)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .build()
        // Media playback too: Android 17 silently mutes sound from apps in the background without it.
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        if (code != listenerCode) {
            listener?.stop(); listener = null; listenerCode = code
            if (code.isNotEmpty()) {
                val main = Handler(Looper.getMainLooper())
                listener = LaunchListener(code, log = { m -> main.post { AppLog.add(m) } }) { live ->
                    main.post { Glasses.launchFromGlasses(live) }
                }.also { it.start() }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() { listener?.stop(); super.onDestroy() }

    companion object {
        /** The saved codes of the Gemini and Gemini Live web apps, separated by a space; empty if there are none. */
        fun launcherCode(c: Context): String {
            val p = c.getSharedPreferences("gg", Context.MODE_PRIVATE)
            return listOf("launch", "launchLive").map { p.getString(it, "")?.trim().orEmpty() }.filter { it.length == 8 }.joinToString(" ")
        }

        fun start(c: Context) { c.startForegroundService(Intent(c, KeepAliveService::class.java)) }

        /** Stops the service unless the glasses launcher still needs it to keep listening. */
        fun stop(c: Context) { if (launcherCode(c).isEmpty()) c.stopService(Intent(c, KeepAliveService::class.java)) }

        fun stopAll(c: Context) { c.stopService(Intent(c, KeepAliveService::class.java)) }
    }
}
