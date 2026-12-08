package app.nurstimme

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Herzstück: Datenbank, Warteschlange, Download, KI, Export. */
object Core {
    private const val TAG = "PureVoice"
    lateinit var ctx: Context
    lateinit var libDir: File
    lateinit var tmpDir: File
    private lateinit var dbFile: File
    val lock = Any()
    lateinit var db: JSONObject
    private val cancel: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val waveCache = ConcurrentHashMap<String, String>()
    @Volatile var ytReady = false
    @Volatile var ytStatus = "Downloader wird vorbereitet …"
    @Volatile var busyListener: ((Boolean, String) -> Unit)? = null
    private val wake = Object()
    private var started = false

    const val MUSIC_LABEL = "Musik/Acapella"

    fun init(c: Context) {
        synchronized(this) { if (started) return; started = true }
        ctx = c.applicationContext
        libDir = File(ctx.filesDir, "library").apply { mkdirs() }
        tmpDir = File(ctx.filesDir, "tmp").apply { mkdirs() }
        dbFile = File(ctx.filesDir, "db.json")
        db = try { JSONObject(dbFile.readText()) } catch (_: Exception) { JSONObject() }
        for (k in listOf("jobs", "tracks", "playlists")) if (!db.has(k)) db.put(k, JSONArray())
        val st = db.optJSONObject("settings") ?: JSONObject().also { db.put("settings", it) }
        if (!st.has("quality")) st.put("quality", "schnell")
        jobs().forEach { j ->
            val s = j.optString("status")
            if (s != "fertig" && s != "fehler" && s != "abgebrochen") {
                j.put("status", "wartet").put("progress", 0).put("step", "")
                if (j.optString("dl") == "läuft") j.remove("dl")
            }
        }
        save()
        checkCrashedAccel()
        accelInfo = prefs.getString("accel_info", "") ?: ""
        Thread({ initYt() }, "yt-init").start()
        Thread({ worker() }, "worker").start()
        Thread({ prefetcher() }, "prefetch").start()
    }

    private fun initYt() {
        try {
            YoutubeDL.getInstance().init(ctx)
            ytReady = true; ytStatus = ""
            wakeUp()
            val prefs = ctx.getSharedPreferences("ns", Context.MODE_PRIVATE)
            if (System.currentTimeMillis() - prefs.getLong("ytupd", 0) > 24 * 3600 * 1000L) {
                updateYt(); prefs.edit().putLong("ytupd", System.currentTimeMillis()).apply()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "yt init", e); ytStatus = "Downloader-Fehler: ${e.message}"
        }
    }

    fun updateYt(): String = try {
        val r = YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)
        "Downloader: " + (if (r == YoutubeDL.UpdateStatus.DONE) "aktualisiert" else "ist aktuell") +
            " (" + (YoutubeDL.getInstance().versionName(ctx) ?: "?") + ")"
    } catch (e: Throwable) { "Aktualisierung fehlgeschlagen: ${e.message}" }

    // ------------------------------------------------------------ Datenbank
    fun jobs(): List<JSONObject> = arr("jobs")
    fun tracks(): List<JSONObject> = arr("tracks")
    fun playlists(): List<JSONObject> = arr("playlists")
    private fun arr(k: String): List<JSONObject> {
        val a = db.getJSONArray(k); return (0 until a.length()).map { a.getJSONObject(it) }
    }
    fun find(k: String, id: String): JSONObject? = arr(k).firstOrNull { it.optString("id") == id }
    fun remove(k: String, o: JSONObject) {
        val a = db.getJSONArray(k)
        for (i in 0 until a.length()) if (a.getJSONObject(i) === o) { a.remove(i); return }
    }
    fun save() = synchronized(lock) {
        val t = File(dbFile.path + ".tmp"); t.writeText(db.toString()); t.renameTo(dbFile)
    }
    fun state(): String = synchronized(lock) {
        JSONObject().put("jobs", db.getJSONArray("jobs")).put("tracks", db.getJSONArray("tracks"))
            .put("playlists", db.getJSONArray("playlists")).put("settings", db.getJSONObject("settings"))
            .put("music_dir", MUSIC_LABEL).put("yt_status", ytStatus).put("accel", accelInfo).toString()
    }
    fun newId() = UUID.randomUUID().toString().replace("-", "").take(10)
    private fun set(j: JSONObject, vararg kv: Pair<String, Any?>) = synchronized(lock) {
        for ((k, v) in kv) if (v == null) j.remove(k) else j.put(k, v)
    }

    fun addLinks(text: String, opts: JSONObject): Int {
        val urls = Regex("https?://\\S+").findAll(text).map { it.value.trimEnd('.', ',', ';', ')') }.toList()
        synchronized(lock) {
            for (u in urls) db.getJSONArray("jobs").put(newJob(u, u, opts))
        }
        save(); wakeUp(); return urls.size
    }

    fun addFile(path: String, name: String, opts: JSONObject): JSONObject {
        val j = newJob("", name.substringBeforeLast('.'), opts).put("local", path)
        synchronized(lock) { db.getJSONArray("jobs").put(j) }
        save(); wakeUp(); return j
    }

    private fun newJob(url: String, title: String, opts: JSONObject) = JSONObject()
        .put("id", newId()).put("url", url).put("title", title).put("status", "wartet").put("step", "")
        .put("progress", 0).put("error", "").put("created", System.currentTimeMillis() / 1000.0).put("opts", opts)

    fun cancelJob(id: String) {
        val j = find("jobs", id) ?: return
        if (j.optString("status") == "wartet" && j.optString("dl") != "läuft") {
            set(j, "status" to "abgebrochen", "step" to "Abgebrochen")
        } else {
            cancel.add(id)
            try { YoutubeDL.getInstance().destroyProcessById(id) } catch (_: Throwable) { }
        }
        save()
    }

    fun wakeUp() = synchronized(wake) { wake.notifyAll() }

    // ------------------------------------------------------------ Worker
    private var sep: Separator? = null
    private var sepQuality = ""

    private fun modelFile(q: String): File {
        val name = if (q == "beste") "Kim_Vocal_2.onnx" else "UVR_MDXNET_1_9703.onnx"
        val f = File(ctx.filesDir, "models/$name")
        if (!f.exists() || f.length() == 0L) {
            f.parentFile!!.mkdirs()
            val part = File(f.path + ".part")
            ctx.assets.open("models/$name").use { inp -> part.outputStream().use { inp.copyTo(it) } }
            part.renameTo(f)
        }
        return f
    }

    private val prefs get() = ctx.getSharedPreferences("ns", Context.MODE_PRIVATE)
    private val threads get() = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    @Volatile var accelInfo = ""

    /** Hat ein Beschleuniger beim letzten Test die App abstürzen lassen? Dann nie wieder verwenden. */
    private fun checkCrashedAccel() {
        val trying = prefs.getString("accel_trying", null) ?: return
        val bad = prefs.getStringSet("accel_bad", emptySet())!!.toMutableSet().apply { add(trying) }
        prefs.edit().putStringSet("accel_bad", bad).remove("accel_trying").commit()
    }

    /** Einmalig messen, welcher Rechenweg auf diesem Handy am schnellsten ist (CPU, XNNPACK, Grafik/NPU). */
    private fun pickAccel(q: String, mix: Stereo, job: JSONObject): String {
        prefs.getString("accel_$q", null)?.let { return it }
        set(job, "step" to "Teste Handy-Beschleunigung (einmalig)", "progress" to 0)
        val f = modelFile(q).path
        val bad = prefs.getStringSet("accel_bad", emptySet())!!
        var refOut: FloatArray? = null; var input: FloatArray? = null
        val times = LinkedHashMap<String, Long>()
        val cands = listOf("cpu", "xnnpack", "nnapi").filter { it !in bad }
        for ((k, c) in cands.withIndex()) {
            prefs.edit().putString("accel_trying", c).commit()
            try {
                Separator(f, threads, c).use { s ->
                    if (input == null) input = s.testInput(mix)
                    s.infer(input!!) // Aufwärmen
                    val t0 = System.nanoTime(); val out = s.infer(input!!); val dt = System.nanoTime() - t0
                    if (refOut == null) refOut = out
                    // Ergebnis muss dem CPU-Ergebnis entsprechen (manche Treiber rechnen falsch)
                    var num = 0.0; var den = 1e-9
                    for (i in out.indices step 7) { val d = out[i] - refOut!![i]; num += d * d; den += refOut!![i] * refOut!![i] }
                    if (num / den < 0.01) times[c] = dt
                }
            } catch (e: Throwable) { Log.w(TAG, "accel $c", e) }
            prefs.edit().remove("accel_trying").commit()
            set(job, "progress" to ((k + 1) * 100 / cands.size))
        }
        val best = times.minByOrNull { it.value }?.key ?: "cpu"
        val cpu = times["cpu"]
        prefs.edit().putString("accel_$q", best).apply()
        accelInfo = if (cpu != null && best != "cpu") "Beschleunigung: " + label(best) + " (" +
            String.format("%.1f", cpu.toDouble() / times[best]!!) + "× schneller)" else "Beschleunigung: CPU"
        prefs.edit().putString("accel_info", accelInfo).apply()
        return best
    }

    fun label(a: String) = when (a) { "nnapi" -> "Grafik-/KI-Chip"; "xnnpack" -> "XNNPACK"; else -> "CPU" }

    fun resetAccel() {
        prefs.edit().remove("accel_schnell").remove("accel_beste").remove("accel_bad").remove("accel_info").apply()
        accelInfo = ""; sep?.close(); sep = null
    }

    private fun separator(quality: String, mix: Stereo, job: JSONObject): Separator {
        val q = if (quality == "beste") "beste" else "schnell"
        val accel = pickAccel(q, mix, job)
        val key = "$q/$accel"
        if (sep == null || sepQuality != key) {
            sep?.close(); sep = null; System.gc()
            sep = try { Separator(modelFile(q).path, threads, accel) } catch (e: Throwable) {
                prefs.edit().putString("accel_$q", "cpu").apply(); Separator(modelFile(q).path, threads, "cpu")
            }
            sepQuality = key
        }
        return sep!!
    }

    private fun worker() {
        while (true) {
            val j = synchronized(lock) { jobs().firstOrNull { it.optString("status") == "wartet" } }
            if (j == null || (j.optString("url").isNotEmpty() && !ytReady && !j.has("local"))) {
                busyListener?.invoke(false, "")
                synchronized(wake) { wake.wait(3000) }
                continue
            }
            busyListener?.invoke(true, j.optString("title"))
            try {
                process(j)
            } catch (e: InterruptedException) {
                set(j, "status" to "abgebrochen", "step" to "Abgebrochen")
            } catch (e: Throwable) {
                Log.e(TAG, "job", e)
                if (cancel.contains(j.optString("id"))) set(j, "status" to "abgebrochen", "step" to "Abgebrochen")
                else set(j, "status" to "fehler", "step" to "Fehler", "error" to friendly(e))
            } finally {
                cancel.remove(j.optString("id"))
                save()
                System.gc()
            }
        }
    }

    private fun prefetcher() {
        while (true) {
            Thread.sleep(1500)
            if (!ytReady) continue
            val next = synchronized(lock) {
                val busy = jobs().any { it.optString("status") == "läuft" }
                if (!busy) null else jobs().firstOrNull {
                    it.optString("status") == "wartet" && it.optString("url").isNotEmpty() &&
                        !it.has("dl") && !it.has("local") && !it.optBoolean("prefetch_failed")
                }
            } ?: continue
            try { fetch(next) } catch (e: Throwable) { set(next, "prefetch_failed" to true) }
        }
    }

    /** Link prüfen + herunterladen. false = war eine Playlist und wurde aufgeteilt. */
    private fun fetch(j: JSONObject): Boolean {
        synchronized(lock) { if (j.has("dl")) return true; j.put("dl", "läuft") }
        try {
            if (expandPlaylist(j)) return false
            val id = j.getString("id")
            val req = YoutubeDLRequest(j.getString("url"))
            req.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
            req.addOption("--no-playlist")
            req.addOption("--no-mtime")
            req.addOption("-o", tmpDir.absolutePath + "/" + id + ".%(ext)s")
            req.addOption("--print", "after_move:title")
            val resp = YoutubeDL.getInstance().execute(req, id, false) { p, _, _ -> set(j, "dlprog" to p.toInt()) }
            if (cancel.contains(id)) throw InterruptedException()
            val title = resp.out.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
            val file = tmpDir.listFiles()?.firstOrNull { it.name.startsWith("$id.") && !it.name.endsWith(".part") }
                ?: throw RuntimeException("Download fehlgeschlagen")
            set(j, "local" to file.absolutePath, "dl" to "fertig")
            if (!title.isNullOrEmpty()) set(j, "title" to title)
            save()
            return true
        } catch (e: Throwable) {
            set(j, "dl" to null); throw e
        }
    }

    private fun expandPlaylist(j: JSONObject): Boolean {
        val url = j.getString("url")
        if (!url.contains("list=") || url.contains("watch?v=") || url.contains("youtu.be/")) return false
        val req = YoutubeDLRequest(url)
        req.addOption("--flat-playlist"); req.addOption("-J")
        val out = YoutubeDL.getInstance().execute(req, j.getString("id"), false, null).out
        val entries = JSONObject(out).optJSONArray("entries") ?: return false
        if (entries.length() == 0) return false
        synchronized(lock) {
            val old = db.getJSONArray("jobs")
            val neu = JSONArray()
            for (i in 0 until old.length()) {
                val o = old.getJSONObject(i)
                if (o === j) {
                    for (k in 0 until entries.length()) {
                        val e = entries.getJSONObject(k)
                        val u = e.optString("url").ifEmpty { "https://www.youtube.com/watch?v=" + e.optString("id") }
                        neu.put(newJob(u, e.optString("title", u), j.optJSONObject("opts") ?: JSONObject()))
                    }
                } else neu.put(o)
            }
            db.put("jobs", neu)
        }
        save(); return true
    }

    private fun process(j: JSONObject) {
        val id = j.getString("id")
        val opts = JSONObject(db.getJSONObject("settings").toString())
        j.optJSONObject("opts")?.let { o -> o.keys().forEach { opts.put(it, o.get(it)) } }
        val cancelled = { cancel.contains(id) }
        set(j, "status" to "läuft", "step" to "Lade herunter", "progress" to 0)
        while (j.optString("dl") == "läuft") {
            set(j, "progress" to j.optInt("dlprog")); if (cancelled()) throw InterruptedException(); Thread.sleep(500)
        }
        if (!j.has("local")) { if (!fetch(j)) return }
        val src = j.getString("local")
        set(j, "step" to "Lade Audio", "progress" to 0)
        val mix = AudioIO.decode(src) { p -> set(j, "progress" to (p * 100).toInt()) }
        if (cancelled()) throw InterruptedException()
        set(j, "step" to "KI trennt Stimme", "progress" to 0)
        val separ = separator(opts.optString("quality", "schnell"), mix, j)
        set(j, "step" to "KI trennt Stimme", "progress" to 0)
        val t0 = System.currentTimeMillis()
        if (separ.accel != "cpu") prefs.edit().putString("accel_trying", separ.accel).commit()
        var voc = try {
            separ.vocals(mix, { p -> set(j, "progress" to (p * 100).toInt()) }, cancelled)
        } finally { prefs.edit().remove("accel_trying").commit() }
        set(j, "ki_sec" to (System.currentTimeMillis() - t0) / 1000)
        var removed = 0.0
        if (opts.optBoolean("remove_pauses", true)) {
            set(j, "step" to "Entferne Pausen", "progress" to 100)
            val r = Cleaner.clean(voc, opts.optString("sensitivity", "mittel"), opts.optDouble("max_pause", 0.6))
            voc = r.first; removed = r.second
        }
        set(j, "step" to "Speichere", "progress" to 100)
        val tid = newId()
        val fname = "$tid.m4a"
        AudioIO.encodeM4a(voc, File(libDir, fname).path)
        synchronized(lock) {
            var title = safeName(j.optString("title"))
            val names = tracks().map { it.optString("title") }.toSet()
            var n = 2; val base = title
            while (title in names) { title = "$base ($n)"; n++ }
            val t = JSONObject().put("id", tid).put("title", title).put("file", fname)
                .put("duration", Math.round(voc.seconds * 10) / 10.0).put("source", j.optString("url"))
                .put("created", System.currentTimeMillis() / 1000.0).put("removed_sec", removed)
            try { exportCopy(t) } catch (e: Throwable) { t.put("export_error", e.message ?: "") }
            val a = db.getJSONArray("tracks")
            val neu = JSONArray().put(t); for (i in 0 until a.length()) neu.put(a.get(i))
            db.put("tracks", neu)
            j.put("status", "fertig").put("step", "Fertig").put("progress", 100).put("track", tid)
        }
        if (src.startsWith(tmpDir.path)) File(src).delete()
        set(j, "local" to null)
        save()
    }

    fun friendly(e: Throwable): String {
        val m = (e.message ?: e.toString()).lowercase()
        return when {
            listOf("unable to resolve", "network", "timed out", "connection", "failed to resolve").any { it in m } ->
                "Keine Internetverbindung oder YouTube nicht erreichbar."
            listOf("unsupported url", "incomplete youtube id", "is not a valid url").any { it in m } -> "Ungültiger Link."
            "sign in" in m || "bot" in m -> "YouTube blockiert gerade. Später nochmal versuchen (Menü: Downloader aktualisieren)."
            "private" in m || "unavailable" in m || "removed" in m -> "Video ist privat oder nicht mehr verfügbar."
            e is OutOfMemoryError || "memory" in m -> "Zu wenig Arbeitsspeicher. Andere Apps schließen und nochmal versuchen."
            else -> (e.message ?: e.toString()).replace("ERROR: ", "").take(200)
        }
    }

    fun safeName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]+"), " ").trim().take(90).ifEmpty { "Acapella" }

    // ------------------------------------------------------------ Export in Musik/Acapella
    fun exportCopy(t: JSONObject) {
        deleteExport(t)
        val src = File(libDir, t.getString("file"))
        val name = safeName(t.getString("title")) + ".m4a"
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Acapella")
                put(MediaStore.Audio.Media.TITLE, t.getString("title"))
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val cr = ctx.contentResolver
            val uri = cr.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)
                ?: throw RuntimeException("Speichern im Musikordner fehlgeschlagen")
            cr.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
            cv.clear(); cv.put(MediaStore.Audio.Media.IS_PENDING, 0); cr.update(uri, cv, null, null)
            t.put("export", uri.toString())
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Acapella")
            dir.mkdirs()
            val dst = File(dir, name); src.copyTo(dst, overwrite = true)
            MediaScannerConnection.scanFile(ctx, arrayOf(dst.path), null, null)
            t.put("export", dst.path)
        }
    }

    fun deleteExport(t: JSONObject) {
        val e = t.optString("export"); if (e.isEmpty()) return
        try {
            if (e.startsWith("content://")) ctx.contentResolver.delete(Uri.parse(e), null, null) else File(e).delete()
        } catch (_: Throwable) { }
        t.remove("export")
    }

    // ------------------------------------------------------------ Bearbeiten
    fun wave(t: JSONObject): String = waveCache.getOrPut(t.getString("file")) {
        val a = AudioIO.decode(File(libDir, t.getString("file")).path)
        JSONObject().put("duration", a.seconds).put("peaks", JSONArray(AudioIO.peaks(a))).toString()
    }

    fun trim(t: JSONObject, start: Double, end: Double, copy: Boolean): JSONObject {
        val src = File(libDir, t.getString("file"))
        val a = AudioIO.decode(src.path)
        val cut = AudioIO.slice(a, start, maxOf(end, start + 0.2))
        val tid = newId()
        AudioIO.encodeM4a(cut, File(libDir, "$tid.m4a").path)
        val dur = Math.round(cut.seconds * 10) / 10.0
        synchronized(lock) {
            val target: JSONObject
            if (copy) {
                target = JSONObject(t.toString()).put("id", tid).put("file", "$tid.m4a")
                    .put("title", t.optString("title") + " (geschnitten)").put("duration", dur)
                    .put("created", System.currentTimeMillis() / 1000.0)
                target.remove("export")
                val a2 = db.getJSONArray("tracks"); val neu = JSONArray()
                for (i in 0 until a2.length()) { val o = a2.getJSONObject(i); if (o === t) neu.put(target); neu.put(o) }
                db.put("tracks", neu)
            } else {
                src.delete(); waveCache.remove(t.getString("file"))
                t.put("file", "$tid.m4a").put("duration", dur); target = t
            }
            try { exportCopy(target) } catch (_: Throwable) { }
            save()
            return target
        }
    }

    fun shareIntent(text: String): String? =
        Regex("https?://\\S+").find(text)?.value
}
