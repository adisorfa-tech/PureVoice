package app.nurstimme

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/** Hält die App wach, solange Lieder umgewandelt werden (auch bei ausgeschaltetem Bildschirm). */
class WorkService : Service() {
    companion object { @Volatile var instance: WorkService? = null; const val CH = "work"; const val ID = 1 }
    private var wl: PowerManager.WakeLock? = null
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { notifyNow(); h.postDelayed(this, 2000) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate(); instance = this
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CH, "Umwandlung", NotificationManager.IMPORTANCE_LOW))
        wl = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NurStimme:work").apply { acquire(6 * 3600 * 1000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
        } catch (_: Throwable) { stopSelf(); return START_NOT_STICKY }
        h.removeCallbacks(tick); h.post(tick)
        return START_NOT_STICKY
    }

    private fun build(): Notification {
        val (title, text, prog) = synchronized(Core.lock) {
            val running = Core.jobs().firstOrNull { it.optString("status") == "läuft" }
            val waiting = Core.jobs().count { it.optString("status") == "wartet" }
            Triple(running?.optString("title") ?: "PureVoice",
                (running?.let { it.optString("step") + " · " + it.optInt("progress") + "%" } ?: "Bereit") +
                    (if (waiting > 0) " · noch $waiting in der Warteschlange" else ""),
                running?.optInt("progress") ?: 0)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(title).setContentText(text).setProgress(100, prog, false)
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(open).build()
    }

    private fun notifyNow() = getSystemService(NotificationManager::class.java).notify(ID, build())

    fun refresh(busy: Boolean) {
        if (!busy) h.post { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }

    override fun onDestroy() {
        h.removeCallbacks(tick); wl?.let { if (it.isHeld) it.release() }; instance = null; super.onDestroy()
    }
}
