package app.nurstimme

import android.app.Application
import android.content.Intent
import android.os.Build

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Core.busyListener = { busy, _ ->
            if (busy && WorkService.instance == null) {
                try {
                    val i = Intent(this, WorkService::class.java)
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
                } catch (_: Throwable) { }
            }
            WorkService.instance?.refresh(busy)
        }
        Core.init(this)
        WebServer.start()
    }
}

object WebServer {
    const val PORT = 8765
    private var server: Server? = null
    fun start() {
        if (server != null) return
        server = Server(PORT).also { it.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
    }
}
