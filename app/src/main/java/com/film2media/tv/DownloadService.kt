package com.film2media.tv

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.concurrent.thread

class Spec(val url: String, val name: String)

class Job(val id: String, val title: String, val name: String, val zip: Boolean, @Volatile var files: List<Spec>) {
    @Volatile var state = "queued" // queued running paused failed done
    @Volatile var index = 0
    @Volatile var done = 0L
    @Volatile var total = 0L
    @Volatile var speed = 0L
    @Volatile var note = ""
    @Volatile var active = false
}

private class Fatal(msg: String) : IOException(msg)

object Dl {
    val jobs = ConcurrentHashMap<String, Job>()
    private var loaded = false

    fun dir(c: Context, id: String) = File(c.getExternalFilesDir(null) ?: c.filesDir, "partial/$id").apply { mkdirs() }
    private fun meta(c: Context) = File(c.filesDir, "jobs").apply { mkdirs() }
    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("f2m_dl", 0)

    private fun root(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "partial")
    fun autoResume(c: Context) = prefs(c).getInt("auto", 1) == 1

    fun write(f: File, s: String) {
        val t = File(f.path + ".tmp"); t.writeText(s); t.renameTo(f)
    }

    @Synchronized fun save(c: Context, j: Job) {
        if (jobs[j.id] !== j) return
        val a = JSONArray()
        j.files.forEach { a.put(JSONObject().put("url", it.url).put("name", it.name)) }
        write(File(meta(c), j.id), JSONObject().put("title", j.title).put("name", j.name).put("zip", j.zip)
            .put("state", j.state).put("done", j.done).put("total", j.total).put("index", j.index)
            .put("note", j.note).put("files", a).toString())
    }

    @Synchronized fun load(c: Context) {
        if (loaded) return
        loaded = true
        meta(c).listFiles()?.forEach { f ->
            try {
                val o = JSONObject(f.readText())
                val a = o.getJSONArray("files")
                val j = Job(f.name, o.getString("title"), o.getString("name"), o.getBoolean("zip"),
                    (0 until a.length()).map { Spec(a.getJSONObject(it).getString("url"), a.getJSONObject(it).getString("name")) })
                // a download that was mid-flight when the app/net died keeps all its saved parts
                j.state = o.getString("state").let { if (it == "running" || it == "queued") (if (autoResume(c)) "queued" else "interrupted") else it }
                j.done = o.optLong("done"); j.total = o.optLong("total"); j.index = o.optInt("index"); j.note = o.optString("note")
                if (j.state == "interrupted") j.note = "stopped unexpectedly, progress is kept"
                jobs[j.id] = j
            } catch (_: Exception) {}
        }
    }

    /** Same names = same id, so re-adding a title with a fresh link continues the old partial file. */
    fun add(c: Context, title: String, name: String, zip: Boolean, files: List<Spec>): Long {
        load(c)
        val id = "d" + Integer.toHexString((name + files.joinToString { it.name }).hashCode())
        val j = jobs.getOrPut(id) { Job(id, title, name, zip, files) }
        j.files = files
        val kept = if (j.state == "done") 0L else retained(c, j)
        if (j.state != "running") { j.state = "queued"; j.note = "" }
        save(c, j)
        kick(c)
        return kept
    }

    /** Bytes of this download that are safely stored on disk right now. */
    fun retained(c: Context, j: Job): Long {
        val d = File(root(c), j.id)
        if (!d.exists()) return 0L
        var n = 0L
        for (i in j.files.indices) {
            val part = File(d, "$i.part")
            val map = File(d, "$i.map")
            if (File(d, "$i.ok").exists() || !map.exists()) { n += if (part.exists()) part.length() else 0L; continue }
            try {
                val a = JSONObject(map.readText()).getJSONArray("got")
                for (k in 0 until a.length()) n += a.getLong(k)
            } catch (_: Exception) { n += if (part.exists()) part.length() else 0L }
        }
        return n
    }

    fun cacheJson(c: Context): String {
        load(c)
        var bytes = 0L; var unfinished = 0
        for (j in jobs.values) if (j.state != "done") { unfinished++; bytes += retained(c, j) }
        root(c).listFiles()?.forEach { d ->
            if (d.isDirectory && !jobs.containsKey(d.name)) bytes += d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        return JSONObject().put("unfinished", unfinished).put("bytes", bytes).toString()
    }

    /** Called every time the app is opened: pick up whatever was interrupted. */
    fun onAppOpen(c: Context) {
        load(c)
        if (autoResume(c)) jobs.values.filter { it.state == "failed" || it.state == "interrupted" }
            .forEach { it.state = "queued"; it.note = ""; save(c, it) }
        if (jobs.values.any { it.state == "queued" || it.state == "running" }) kick(c)
    }

    fun resumeAll(c: Context) {
        jobs.values.filter { it.state == "paused" || it.state == "failed" || it.state == "interrupted" }
            .forEach { it.state = "queued"; it.note = ""; save(c, it) }
        kick(c)
    }

    fun clearFinished(c: Context) { jobs.values.filter { it.state == "done" }.forEach { remove(c, it.id) } }

    fun clearCache(c: Context) {
        jobs.keys.toList().forEach { remove(c, it) }
        root(c).deleteRecursively()
    }

    fun kick(c: Context) {
        try { ContextCompat.startForegroundService(c, Intent(c, DownloadService::class.java)) } catch (_: Exception) {}
    }

    fun pause(c: Context, id: String) { jobs[id]?.let { it.state = "paused"; save(c, it) } }
    fun resume(c: Context, id: String) { jobs[id]?.let { it.state = "queued"; it.note = ""; save(c, it); kick(c) } }
    @Synchronized fun remove(c: Context, id: String) {
        jobs.remove(id)?.state = "paused"
        File(meta(c), id).delete()
        dir(c, id).deleteRecursively()
    }

    fun json(c: Context): String {
        load(c)
        val a = JSONArray()
        for (j in jobs.values.sortedBy { it.title }) {
            val mb = { n: Long -> "%.1f MB".format(n / 1048576.0) }
            var sub = mb(j.done) + (if (j.total > 0) " / " + mb(j.total) else "")
            if (j.state == "running") sub += " · " + mb(j.speed) + "/s"
            if (j.zip) sub = "File ${j.index + 1}/${j.files.size} · $sub"
            if (j.note.isNotEmpty()) sub += " · " + j.note
            val cur = if (j.total > 0) j.done.toDouble() / j.total else 0.0
            val pct = if (j.state == "done") 100 else ((if (j.zip) (j.index + cur) / j.files.size else cur) * 100).toInt()
            a.put(JSONObject().put("id", j.id).put("title", j.title).put("state", j.state).put("pct", pct.coerceIn(0, 100)).put("sub", sub))
        }
        return a.toString()
    }
}

/** Multi-connection, resumable downloader. Progress lives on disk, so a crash or dead network loses almost nothing. */
class DownloadService : Service() {
    private val ui = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Dl.load(this)
        if (Build.VERSION.SDK_INT >= 26) (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel("f2m_downloads", "Downloads", NotificationManager.IMPORTANCE_LOW))
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "f2m:dl")
        wifi = (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager)
            .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "f2m:dl")
        try { wake?.acquire(); wifi?.acquire() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        try { wake?.release(); wifi?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(4001, notif(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(4001, notif())
        } catch (_: Exception) { stopSelf(); return START_NOT_STICKY }
        ui.removeCallbacksAndMessages(null)
        tick()
        return START_STICKY
    }

    private fun notif(): Notification {
        val run = Dl.jobs.values.filter { it.state == "running" }
        val wait = Dl.jobs.values.filter { it.state == "queued" }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val title = if (run.isEmpty() && wait.isNotEmpty()) "Film2Media: waiting for Wi-Fi" else "Film2Media: ${run.size} downloading"
        return NotificationCompat.Builder(this, "f2m_downloads").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText((run + wait).joinToString { it.title }).setOnlyAlertOnce(true).setContentIntent(open).build()
    }

    private fun netAllowed(): Boolean {
        if (Dl.prefs(this).getInt("wifi", 0) == 0) return true
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= 23) {
                val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            } else {
                @Suppress("DEPRECATION") val t = cm.activeNetworkInfo?.type
                t == ConnectivityManager.TYPE_WIFI || t == ConnectivityManager.TYPE_ETHERNET
            }
        } catch (_: Exception) { true }
    }

    private fun tick() {
        val max = Dl.prefs(this).getInt("jobs", 1)
        val okNet = netAllowed()
        if (!okNet) for (j in Dl.jobs.values.filter { it.state == "running" }) { j.state = "queued"; j.note = "waiting for Wi-Fi" } // parts stay on disk
        for (j in Dl.jobs.values.filter { it.state == "queued" && !it.active }) {
            if (!okNet) { j.note = "waiting for Wi-Fi"; continue }
            if (Dl.jobs.values.count { it.active } >= max) break
            j.active = true; j.state = "running"; j.note = ""
            thread { run(j) }
        }
        try { // don't keep the CPU/Wi-Fi awake while only waiting
            if (Dl.jobs.values.any { it.active }) { if (wake?.isHeld == false) wake?.acquire(); if (wifi?.isHeld == false) wifi?.acquire() }
            else { if (wake?.isHeld == true) wake?.release(); if (wifi?.isHeld == true) wifi?.release() }
        } catch (_: Exception) {}
        if (Dl.jobs.values.none { it.active || it.state == "queued" }) { stopForeground(true); stopSelf(); return }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(4001, notif())
        ui.postDelayed({ tick() }, 1000)
    }

    private fun run(j: Job) {
        try {
            val d = Dl.dir(this, j.id)
            for ((i, f) in j.files.withIndex()) {
                if (j.state != "running") return
                j.index = i
                if (!File(d, "$i.ok").exists() && !fetch(j, f.url, File(d, "$i.part"), File(d, "$i.map"))) return
                File(d, "$i.ok").createNewFile()
            }
            j.note = "saving…"
            export(j, d)
            if (Dl.jobs[j.id] === j) { j.state = "done"; j.note = "Downloads/Film2Media"; d.deleteRecursively() }
        } catch (e: Exception) {
            if (j.state == "running") { j.state = "failed"; j.note = e.message ?: "error" }
        } finally {
            j.speed = 0; j.active = false
            Dl.save(this, j)
        }
    }

    private fun open(url: String, from: Long, to: Long): HttpURLConnection {
        var cur = url
        val origin = getSharedPreferences("f2m_state", 0).getString("resolved", null) ?: LocalServer.DEFAULT_ORIGIN
        repeat(8) {
            val c = URL(cur).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 30000
            c.readTimeout = 45000
            c.setRequestProperty("User-Agent", LocalServer.UA)
            c.setRequestProperty("Referer", "$origin/")
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("Range", "bytes=$from-" + (if (to >= 0) "$to" else ""))
            val code = c.responseCode
            if (code in listOf(401, 403, 404, 410)) throw Fatal("HTTP $code: sign in or re-add from the title page")
            if (code in 300..399) { cur = URL(URL(cur), c.getHeaderField("Location")).toString(); c.disconnect() }
            else if (code >= 400) { c.disconnect(); throw IOException("HTTP $code") }
            else return c
        }
        throw IOException("Too many redirects")
    }

    private fun backoff(j: Job, tries: Int) {
        j.note = "waiting for network, retrying"
        val end = System.currentTimeMillis() + minOf(30000L, 1000L shl minOf(tries, 5))
        while (j.state == "running" && System.currentTimeMillis() < end) Thread.sleep(250)
    }

    /** Returns false if paused. Retries network errors forever. */
    private fun fetch(j: Job, url: String, part: File, map: File): Boolean {
        var size = -1L
        var ranged = false
        var tries = 0
        while (size < 0) {
            if (j.state != "running") return false
            try {
                val c = open(url, 0, 0)
                ranged = c.responseCode == 206
                size = (if (ranged) c.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        else c.getHeaderField("Content-Length")?.toLongOrNull()) ?: 0L
                c.disconnect()
            } catch (e: Fatal) { if (tries >= 5) throw e; backoff(j, tries++) } catch (e: IOException) { backoff(j, tries++) }
        }
        j.note = if (ranged) "" else "server can't resume this one"
        j.total = size
        if (!ranged || size == 0L) { // plain single stream, restarts from zero
            val c = open(url, 0, -1)
            j.done = 0
            c.inputStream.use { ins -> FileOutputStream(part).use { out ->
                val b = ByteArray(65536)
                while (true) {
                    if (j.state != "running") return false
                    val n = ins.read(b); if (n < 0) break
                    out.write(b, 0, n); j.done += n
                }
            } }
            if (size > 0 && j.done != size) throw IOException("Incomplete, tap Resume")
            return true
        }
        val chunk = 1048576L
        val count = ((size + chunk - 1) / chunk).toInt()
        val got = AtomicLongArray(count)
        try {
            val o = JSONObject(map.readText())
            if (o.getLong("size") == size && part.exists()) {
                val a = o.getJSONArray("got")
                for (i in 0 until count) got.set(i, a.getLong(i))
            }
        } catch (_: Exception) {}
        val sum = { (0 until count).sumOf { got.get(it) } }
        val checkpoint = { Dl.write(map, JSONObject().put("size", size).put("got", JSONArray((0 until count).map { got.get(it) })).toString()) }
        val next = AtomicInteger()
        val fatal = java.util.concurrent.atomic.AtomicReference<Exception?>()
        val workers = List(Dl.prefs(this).getInt("conn", 4)) {
            thread {
                try {
                    RandomAccessFile(part, "rw").use { raf ->
                        val b = ByteArray(32768)
                        while (j.state == "running" && fatal.get() == null) {
                            val i = next.getAndIncrement()
                            if (i >= count) break
                            val start = i * chunk
                            val len = minOf(chunk, size - start)
                            var t = 0
                            while (got.get(i) < len && j.state == "running" && fatal.get() == null) {
                                try {
                                    val c = open(url, start + got.get(i), start + len - 1)
                                    if (c.responseCode != 206) throw IOException("Range ignored")
                                    c.inputStream.use { ins ->
                                        raf.seek(start + got.get(i))
                                        while (j.state == "running" && got.get(i) < len) {
                                            val n = ins.read(b, 0, minOf(b.size.toLong(), len - got.get(i)).toInt())
                                            if (n < 0) break
                                            raf.write(b, 0, n); got.addAndGet(i, n.toLong()); t = 0; j.note = ""
                                        }
                                    }
                                    if (got.get(i) < len) backoff(j, t++)
                                } catch (e: Fatal) { if (t >= 5) fatal.set(e) else backoff(j, t++) } catch (e: IOException) { backoff(j, t++) }
                            }
                        }
                    }
                } catch (e: Exception) { fatal.set(e) }
            }
        }
        var last = sum()
        while (workers.any { it.isAlive }) {
            Thread.sleep(1000)
            val now = sum(); j.speed = now - last; last = now; j.done = now
            if (Dl.jobs[j.id] === j) { checkpoint(); Dl.save(this, j) }
        }
        fatal.get()?.let { throw it }
        j.done = sum()
        if (Dl.jobs[j.id] === j) checkpoint()
        return j.done == size
    }

    private fun export(j: Job, d: File) {
        val name = j.name
        val mime = if (j.zip) "application/zip" else "video/x-matroska"
        var uri: android.net.Uri? = null
        val out: OutputStream = if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues()
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime)
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Film2Media")
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1)
            uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("Can't create file")
            contentResolver.openOutputStream(uri!!) ?: throw IOException("Can't write file")
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Film2Media")
            dir.mkdirs(); FileOutputStream(File(dir, name))
        }
        try {
            out.buffered(262144).use { o ->
                if (j.zip) {
                    val z = ZipStream(o)
                    val b = ByteArray(262144)
                    j.files.forEachIndexed { i, f ->
                        z.beginEntry(f.name)
                        File(d, "$i.part").inputStream().use { s -> while (true) { val n = s.read(b); if (n < 0) break; z.write(b, 0, n) } }
                        z.endEntry()
                    }
                    z.finish()
                } else File(d, "0.part").inputStream().use { it.copyTo(o, 262144) }
            }
            uri?.let { contentResolver.update(it, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
        } catch (e: Exception) {
            uri?.let { contentResolver.delete(it, null, null) }
            throw IOException("Couldn't save (storage full?). Tap Resume")
        }
    }
}
