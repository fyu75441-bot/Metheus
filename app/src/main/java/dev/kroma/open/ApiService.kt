package dev.kroma.open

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

/**
 * Keeps the local picture API ([LocalApi]) listening while another app (SillyTavern) is in front: a foreground service with
 * its own quiet notification for as long as the API is on in Settings. Without it Android freezes the app in the background
 * and the other app's request finds no one. No wake lock while it waits; a picture, once asked for, has GenService's.
 */
class ApiService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Lang.load(this)
        val prefs = getSharedPreferences("kroma", MODE_PRIVATE)
        val lan = prefs.getBoolean("api_lan", false); val port = LocalApi.portOf(prefs)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, tr(R.string.local_api), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, CH).setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(tr(R.string.local_api_on)).setContentText((if (lan) "0.0.0.0" else "127.0.0.1") + ":" + port)
            .setOngoing(true).setContentIntent(open).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(ID, n)
        if (!LocalApi.start(lan, port, this)) { stopSelf() }
        return START_NOT_STICKY
    }

    override fun onDestroy() { LocalApi.stop(); super.onDestroy() }

    companion object {
        private const val CH = "local_api"; private const val ID = 3
        fun start(ctx: Context) { runCatching { ctx.startForegroundService(Intent(ctx, ApiService::class.java)) }.onFailure { Logs.add("local API service: ${it.message}") } }
        fun stop(ctx: Context) { runCatching { ctx.stopService(Intent(ctx, ApiService::class.java)) } }
    }
}
