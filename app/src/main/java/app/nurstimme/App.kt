package app.nurstimme

import android.app.Application
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Absturzberichte speichern, damit sie beim nächsten Start angezeigt werden
        val crashFile = File(filesDir, "crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { crashFile.writeText("Thread: ${t.name}\n" + Log.getStackTraceString(e)) } catch (_: Throwable) { }
            prev?.uncaughtException(t, e)
        }
        Core.busyListener = { busy, _ ->
            if (busy && WorkService.instance == null) {
                try {
                    val i = Intent(this, WorkService::class.java)
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
                } catch (_: Throwable) { }
            }
            WorkService.instance?.refresh(busy)
        }
        try { Core.init(this) } catch (e: Throwable) { WebServer.error = "Start-Fehler: " + Log.getStackTraceString(e) }
        WebServer.start()
    }
}

object WebServer {
    @Volatile var port = 0; private set
    @Volatile var error: String? = null
    private var server: Server? = null

    /** Freien Port suchen (z. B. falls die Termux-Version noch läuft). */
    fun start() {
        if (server != null) return
        for (p in listOf(38517, 38518, 38519, 38520, 0)) {
            try {
                val s = Server(p)
                s.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                server = s; port = s.listeningPort; return
            } catch (e: Throwable) {
                error = "Server konnte nicht starten: ${e.message}"
            }
        }
    }
}
