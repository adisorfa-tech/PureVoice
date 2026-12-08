package app.nurstimme

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var root: android.widget.FrameLayout
    private var fileCb: ValueCallback<Array<Uri>>? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0F1A17")
        window.navigationBarColor = Color.parseColor("#0B1411")
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0F1A17"))
        // Inhalt nicht unter Uhr/Akku-Leiste und Navigationsleiste zeichnen
        root = android.widget.FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#0F1A17"))
        root.addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false) // überall gleich: randlos, Abstände setzen wir selbst
            root.setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                v.setPadding(0, b.top, 0, maxOf(b.bottom, ime.bottom))
                android.view.WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        web.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; mediaPlaybackRequiresUserGesture = false
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(v: WebView, req: android.webkit.WebResourceRequest, err: android.webkit.WebResourceError) {
                if (req.isForMainFrame) v.postDelayed({ v.reload() }, 700)
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                startActivityForResult(Intent.createChooser(i, "Datei wählen"), 7)
                return true
            }
        }
        val crash = File(filesDir, "crash.txt")
        if (crash.exists()) {
            val text = crash.readText(); crash.delete()
            showError("Die App ist beim letzten Mal abgestürzt. Bitte mach einen Screenshot davon und schick ihn an Claude.\n\n$text")
        }
        if (WebServer.port == 0) WebServer.start()
        if (WebServer.port == 0) showError(WebServer.error ?: "Server konnte nicht starten.")
        else web.loadUrl("http://127.0.0.1:${WebServer.port}/")
        askPermissions()
        handleShare(intent)
    }

    private fun showError(text: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle("PureVoice – Fehler")
            .setMessage(text.take(3000))
            .setPositiveButton("Kopieren") { _, _ ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Fehler", text))
                Toast.makeText(this, "Kopiert", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("OK", null)
            .show()
    }

    /** Handy-Ordner Musik/Acapella in der Dateien-App öffnen. */
    private fun openMusicFolder() {
        val uri = android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:Music/Acapella")
        val tries = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, android.provider.DocumentsContract.Document.MIME_TYPE_DIR),
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.document/root"),
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, uri)
        )
        for (i in tries) {
            try {
                startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); return
            } catch (_: Throwable) { }
        }
        Toast.makeText(this, "Öffne die Dateien-App → Musik → Acapella", Toast.LENGTH_LONG).show()
    }

    /** Acapella teilen (WhatsApp, E-Mail …). */
    private fun shareTrack(id: String) {
        val t = Core.find("tracks", id) ?: return
        val e = t.optString("export")
        val uri: Uri = when {
            e.startsWith("content://") -> Uri.parse(e)
            else -> {
                Toast.makeText(this, "Datei ist im Ordner Musik/Acapella", Toast.LENGTH_LONG).show(); return
            }
        }
        val i = Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_TITLE, t.optString("title")).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "Acapella teilen"))
    }

    /** Mehrere Acapellas auf einmal teilen. */
    private fun shareTracks(ids: List<String>) {
        val uris = ArrayList<Uri>()
        for (id in ids) {
            val e = Core.find("tracks", id)?.optString("export") ?: continue
            if (e.startsWith("content://")) uris += Uri.parse(e)
        }
        if (uris.isEmpty()) { Toast.makeText(this, "Dateien sind im Ordner Musik/Acapella", Toast.LENGTH_LONG).show(); return }
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.setType("audio/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "${uris.size} Acapella(s) teilen"))
    }

    private fun askPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShare(intent) }

    /** Link aus der YouTube-App über „Teilen“ empfangen. */
    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val n = Core.addLinks(text, JSONObject())
        Toast.makeText(this, if (n > 0) "$n Link(s) in der Warteschlange" else "Kein Link gefunden", Toast.LENGTH_SHORT).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 7) return
        val uris = mutableListOf<Uri>()
        if (resultCode == RESULT_OK && data != null) {
            data.clipData?.let { c -> for (k in 0 until c.itemCount) uris += c.getItemAt(k).uri }
            if (uris.isEmpty()) data.data?.let { uris += it }
        }
        fileCb?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray()); fileCb = null
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.goBack&&window.goBack()") { r -> if (r != "true") moveTaskToBack(true) }
    }

    inner class Bridge {
        @JavascriptInterface fun paste(): String {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        }
        @JavascriptInterface fun play(idsJson: String, start: Int) {
            val a = JSONArray(idsJson); val ids = (0 until a.length()).map { a.getString(it) }
            runOnUiThread { Player.play(ids, start) }
        }
        @JavascriptInterface fun toggle() = runOnUiThread { Player.toggle() }
        @JavascriptInterface fun pause() = runOnUiThread { Player.pause() }
        @JavascriptInterface fun next() = runOnUiThread { Player.next() }
        @JavascriptInterface fun prev() = runOnUiThread { Player.prev() }
        @JavascriptInterface fun seek(sec: Double) = runOnUiThread { Player.seek((sec * 1000).toLong()) }
        @JavascriptInterface fun state(): String = Player.state()
        @JavascriptInterface fun setBars(bg: String, nav: String, light: Boolean) = runOnUiThread {
            try {
                window.statusBarColor = Color.parseColor(bg); window.navigationBarColor = Color.parseColor(nav)
                web.setBackgroundColor(Color.parseColor(bg)); root.setBackgroundColor(Color.parseColor(bg))
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = if (light)
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
            } catch (_: Throwable) { }
        }
        @JavascriptInterface fun openFolder() = runOnUiThread { openMusicFolder() }
        @JavascriptInterface fun share(trackId: String) = runOnUiThread { shareTrack(trackId) }
        @JavascriptInterface fun shareMany(idsJson: String) {
            val a = JSONArray(idsJson); val ids = (0 until a.length()).map { a.getString(it) }
            runOnUiThread { shareTracks(ids) }
        }
        @JavascriptInterface fun version(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }
    }
}
