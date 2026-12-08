package app.nurstimme

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder

/** Lokaler Mini-Server für die Oberfläche (gleiche API wie die Termux-Version). */
class Server(port: Int) : NanoHTTPD("127.0.0.1", port) {

    private fun json(s: String, status: Response.Status = Response.Status.OK): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", s).apply { addHeader("Cache-Control", "no-store") }

    private fun ok() = json("{\"ok\":true}")
    private fun notFound() = json("{\"error\":\"nicht gefunden\"}", Response.Status.NOT_FOUND)

    private fun body(s: IHTTPSession): ByteArray {
        val len = s.headers["content-length"]?.toLongOrNull() ?: 0L
        if (len <= 0) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(65536); var left = len
        while (left > 0) {
            val n = s.inputStream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buf, 0, n); left -= n
        }
        return out.toByteArray()
    }

    private fun bodyToFile(s: IHTTPSession, f: File) {
        val len = s.headers["content-length"]?.toLongOrNull() ?: 0L
        f.outputStream().use { o ->
            val buf = ByteArray(65536); var left = len
            while (left > 0) {
                val n = s.inputStream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                o.write(buf, 0, n); left -= n
            }
        }
    }

    private fun jbody(s: IHTTPSession): JSONObject =
        try { JSONObject(String(body(s), Charsets.UTF_8).ifBlank { "{}" }) } catch (_: Exception) { JSONObject() }

    private val types = mapOf("html" to "text/html; charset=utf-8", "js" to "application/javascript",
        "css" to "text/css", "svg" to "image/svg+xml", "webmanifest" to "application/manifest+json",
        "json" to "application/json", "png" to "image/png")

    override fun serve(s: IHTTPSession): Response = try { route(s) } catch (e: Throwable) {
        json(JSONObject().put("error", Core.friendly(e)).toString(), Response.Status.INTERNAL_ERROR)
    }

    private fun route(s: IHTTPSession): Response {
        val p = URLDecoder.decode(s.uri, "UTF-8")
        if (s.method == Method.GET) {
            if (p == "/") return asset("web/index.html")
            if (p.startsWith("/media/")) return media(s, File(Core.libDir, File(p).name))
            if (p == "/api/state") return json(Core.state())
            Regex("/api/tracks/(\\w+)/wave").matchEntire(p)?.let { m ->
                val t = Core.find("tracks", m.groupValues[1]) ?: return notFound()
                return json(Core.wave(t))
            }
            val name = p.trimStart('/')
            if (!name.contains("..")) return asset("web/$name")
            return notFound()
        }
        if (s.method != Method.POST) return notFound()
        when (p) {
            "/api/jobs" -> {
                val b = jbody(s)
                val n = Core.addLinks(b.optString("links"), b.optJSONObject("opts") ?: JSONObject())
                return json(JSONObject().put("added", n).toString())
            }
            "/api/upload" -> {
                val name = URLDecoder.decode(s.headers["x-filename"] ?: "datei", "UTF-8")
                val opts = try { JSONObject(URLDecoder.decode(s.headers["x-opts"] ?: "{}", "UTF-8")) } catch (_: Exception) { JSONObject() }
                val f = File(Core.tmpDir, Core.newId() + "_" + Core.safeName(name))
                bodyToFile(s, f)
                return json(Core.addFile(f.path, name, opts).toString())
            }
            "/api/settings" -> {
                val b = jbody(s)
                synchronized(Core.lock) { val st = Core.db.getJSONObject("settings"); b.keys().forEach { st.put(it, b.get(it)) } }
                Core.save(); return ok()
            }
            "/api/jobs/clear" -> {
                synchronized(Core.lock) {
                    val keep = JSONArray()
                    Core.jobs().filter { it.optString("status") in setOf("wartet", "läuft") }.forEach { keep.put(it) }
                    Core.db.put("jobs", keep)
                }
                Core.save(); return ok()
            }
            "/api/accel/reset" -> { Core.resetAccel(); return ok() }
            "/api/update" -> return json(JSONObject().put("message", Core.updateYt()).toString())
            "/api/playlists" -> {
                val b = jbody(s)
                val pl = JSONObject().put("id", Core.newId()).put("name", b.optString("name").ifEmpty { "Playlist" })
                    .put("tracks", b.optJSONArray("tracks") ?: JSONArray())
                synchronized(Core.lock) { Core.db.getJSONArray("playlists").put(pl) }
                Core.save(); return json(pl.toString())
            }
        }
        Regex("/api/jobs/(\\w+)/(cancel|retry|remove)").matchEntire(p)?.let { m ->
            val j = Core.find("jobs", m.groupValues[1]) ?: return notFound()
            when (m.groupValues[2]) {
                "cancel" -> Core.cancelJob(j.getString("id"))
                "retry" -> {
                    synchronized(Core.lock) {
                        j.put("status", "wartet").put("step", "").put("progress", 0).put("error", "")
                        j.remove("dl"); j.remove("prefetch_failed")
                    }
                    Core.save(); Core.wakeUp()
                }
                "remove" -> if (j.optString("status") != "läuft") {
                    synchronized(Core.lock) { Core.remove("jobs", j) }; Core.save()
                }
            }
            return ok()
        }
        Regex("/api/tracks/(\\w+)/(trim|rename|delete)").matchEntire(p)?.let { m ->
            val t = Core.find("tracks", m.groupValues[1]) ?: return notFound()
            val b = jbody(s)
            when (m.groupValues[2]) {
                "trim" -> return json(Core.trim(t, b.getDouble("start"), b.getDouble("end"), b.optBoolean("copy")).toString())
                "rename" -> synchronized(Core.lock) {
                    t.put("title", Core.safeName(b.optString("title", t.optString("title"))))
                    try { Core.exportCopy(t) } catch (_: Throwable) { }
                }
                "delete" -> synchronized(Core.lock) {
                    Core.remove("tracks", t)
                    Core.playlists().forEach { pl ->
                        val a = pl.getJSONArray("tracks"); val keep = JSONArray()
                        for (i in 0 until a.length()) if (a.getString(i) != t.getString("id")) keep.put(a.getString(i))
                        pl.put("tracks", keep)
                    }
                    File(Core.libDir, t.getString("file")).delete()
                    if (b.optBoolean("device")) Core.deleteExport(t)
                }
            }
            Core.save(); return ok()
        }
        Regex("/api/playlists/(\\w+)/(update|delete)").matchEntire(p)?.let { m ->
            val pl = Core.find("playlists", m.groupValues[1]) ?: return notFound()
            val b = jbody(s)
            synchronized(Core.lock) {
                if (m.groupValues[2] == "delete") Core.remove("playlists", pl) else {
                    if (b.has("name") && b.optString("name").isNotEmpty()) pl.put("name", b.getString("name"))
                    b.optJSONArray("tracks")?.let { a ->
                        val keep = JSONArray()
                        for (i in 0 until a.length()) if (Core.find("tracks", a.getString(i)) != null) keep.put(a.getString(i))
                        pl.put("tracks", keep)
                    }
                }
            }
            Core.save(); return ok()
        }
        return notFound()
    }

    private fun asset(path: String): Response = try {
        val bytes = Core.ctx.assets.open(path).use { it.readBytes() }
        val ext = path.substringAfterLast('.')
        newFixedLengthResponse(Response.Status.OK, types[ext] ?: "application/octet-stream",
            java.io.ByteArrayInputStream(bytes), bytes.size.toLong())
    } catch (_: Exception) { notFound() }

    private fun media(s: IHTTPSession, f: File): Response {
        if (!f.isFile) return notFound()
        val size = f.length()
        val range = s.headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val (a, b) = range.removePrefix("bytes=").split("-", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            var start = 0L; var end = size - 1
            if (a.isNotEmpty()) { start = a.toLong(); if (b.isNotEmpty()) end = b.toLong() } else if (b.isNotEmpty()) start = size - b.toLong()
            end = minOf(end, size - 1)
            if (start > end) return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "")
            val inp = FileInputStream(f); inp.skip(start)
            return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, "audio/mp4", inp, end - start + 1).apply {
                addHeader("Content-Range", "bytes $start-$end/$size"); addHeader("Accept-Ranges", "bytes")
            }
        }
        return newFixedLengthResponse(Response.Status.OK, "audio/mp4", FileInputStream(f), size).apply {
            addHeader("Accept-Ranges", "bytes")
        }
    }
}
