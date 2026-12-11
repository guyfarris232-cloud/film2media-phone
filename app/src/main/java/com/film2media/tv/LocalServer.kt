package com.film2media.tv

import android.content.Context
import androidx.core.text.HtmlCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.Executors

/**
 * In-app replacement for the old Python server.py.
 * Serves the bundled UI (assets/web) and the API endpoints under /api on 127.0.0.1.
 */
class LocalServer(private val ctx: Context) {

    companion object {
        const val FIXED_PORT = 18788
        const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        const val DEFAULT_ORIGIN = "http://daneshpaz.top"
        private val RI = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        private val I = setOf(RegexOption.IGNORE_CASE)
    }

    private val prefs = ctx.getSharedPreferences("f2m_state", Context.MODE_PRIVATE)
    private val cookieManager = java.net.CookieManager(null, CookiePolicy.ACCEPT_ALL)
    private val lock = Any()
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    var port = 0
        private set

    // ---------- regexes ----------
    private val rxCardA = Regex("""<a[^>]+href="(https?://[^"]*(?:/series/|/\d{4,}/)[^"]*)"[^>]*>(.*?)</a>""", RI)
    private val rxImg = Regex("""<img[^>]+(?:data-src|src)="([^"]+)"[^>]*""", RI)
    private val rxArticle = Regex("""<article[^>]*>(.*?)</article>""", RI)
    private val rxArtLink = Regex("""href="(https?://[^"]*(?:/series/|/\d{4,}/)[^"]*)"[^>]*""", I)
    private val rxHead = Regex("""<h[23][^>]*>(.*?)</h[23]>""", RI)
    private val rxTitleAttr = Regex("""title="([^"]+)"[^>]*""")
    private val rxH1 = Regex("""<h1[^>]*>(.*?)</h1>""", RI)
    private val rxTitleTag = Regex("""<title>([^<]+)""", I)
    private val rxOgImage = Regex("""<meta[^>]+property="og:image"[^>]+content="([^"]+)"[^>]*""", I)
    private val rxPosterDiv = Regex("""<div[^>]+class="[^"]*poster[^"]*"[^>]*>.*?<img[^>]+(?:data-src|src)="([^"]+)"[^>]*""", RI)
    private val rxOgDesc = Regex("""<meta[^>]+property="og:description"[^>]+content="([^"]+)"[^>]*""", I)
    private val rxDescDiv = Regex("""<div[^>]+class="[^"]*(?:story|summary|excerpt|description)[^"]*"[^>]*>(.*?)</div>""", RI)
    private val rxMkv = Regex("""https?://[^"'<>\s]+\.mkv[^"'<>\s]*""", I)
    private val rxSub = Regex("""https?://[^"'<>\s]+\.(?:srt|vtt|ass)[^"'<>\s]*""", I)
    private val rxEp = Regex("""^(.+)\.S(\d+)E(\d+)((?:E\d+)*)\.(.*)${'$'}""", I)
    private val rxQuality = Regex("""(2160|1080|720|480)p""", I)
    private val rxAuthBtn = Regex("""<button[^>]*id="authbutton"[^>]*>""")
    private val rxValue = Regex("""value="([^"]*)"[^>]*""")
    private val rxNative = Regex("""<input[^>]*name="native"[^>]*value="([^"]*)"[^>]*""")
    private val rxGenre = Regex("""href="(https://www\.daneshpaz\.top/genres/[^"]+)"[^>]*>(.*?)</a>""", RI)
    private val rxAlert = Regex("""class="[^"]*alert[^"]*"[^>]*>([^<]{3,200})""")
    private val rxUser = Regex("""نام کاربری\s*:?\s*<[^>]*>\s*([^<]+)""")
    private val rxOriginOf = Regex("""^(https?://[^/]+)""")

    // ---------- lifecycle ----------
    fun start() {
        loadCookies()
        val addr = InetAddress.getByName("127.0.0.1")
        val ss = try {
            ServerSocket(FIXED_PORT, 50, addr)   // fixed port keeps localStorage (history/continue) stable
        } catch (e: BindException) {
            ServerSocket(0, 50, addr)
        }
        server = ss
        port = ss.localPort
        startWatchdog(ss)
        val t = Thread {
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    pool.execute { handle(s) }
                } catch (e: Exception) {
                    if (ss.isClosed) break
                }
            }
        }
        t.isDaemon = true
        t.start()
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    // ---------- state ----------
    private fun normBase(u: String): String {
        var t = u.trim()
        if (t.isEmpty()) return ""
        if (!t.startsWith("http://") && !t.startsWith("https://")) t = "http://$t"
        return rxOriginOf.find(t)?.groupValues?.get(1)?.trimEnd('/') ?: ""
    }
    private fun bases(): List<String> {
        val l = LinkedHashSet<String>()
        l.add(DEFAULT_ORIGIN)
        for (x in (prefs.getString("bases", "") ?: "").split("\n")) normBase(x).let { if (it.isNotEmpty()) l.add(it) }
        return l.toList()
    }
    private fun saveBases(l: List<String>) {
        prefs.edit().putString("bases", l.filter { it != DEFAULT_ORIGIN }.joinToString("\n")).apply()
    }
    private fun activeBase(): String {
        val a = normBase(prefs.getString("active_base", "") ?: "")
        return if (a.isNotEmpty()) a else DEFAULT_ORIGIN
    }
    // The user's base URL, resolved through the site's redirects (e.g. http://daneshpaz.top -> https://www.daneshpaz.top).
    // Login/POST requests must go to the final host, otherwise the redirect turns the POST into a GET and login fails.
    private fun origin(): String {
        val base = activeBase()
        if ((prefs.getString("resolved_for", "") ?: "") == base) {
            val r = prefs.getString("resolved", "") ?: ""
            if (r.isNotEmpty()) return r
        }
        return base
    }
    private fun username(): String = prefs.getString("username", "") ?: ""
    private fun updateOriginFrom(finalUrl: String) {
        val o = rxOriginOf.find(finalUrl)?.groupValues?.get(1) ?: return
        prefs.edit().putString("resolved_for", activeBase()).putString("resolved", o).apply()
    }

    /** Same path/query on every known host variant (active base, saved bases, www / non-www, https / http). */
    private fun hostVariants(url: String): List<String> {
        val m = Regex("""^(https?://[^/]+)(.*)$""", RI).find(url) ?: return listOf(url)
        val rest = m.groupValues[2]
        val host = m.groupValues[1].substringAfter("://")
        val bare = host.removePrefix("www.")
        val o = LinkedHashSet<String>()
        o.add(m.groupValues[1])
        o.add(origin())
        o.addAll(bases())
        o.add("https://$bare"); o.add("https://www.$bare"); o.add("http://$bare")
        return o.map { it + rest }.distinct()
    }

    // ---------- cookies ----------
    private fun loadCookies() {
        try {
            val raw = prefs.getString("cookies", "") ?: ""
            for (line in raw.split("\n")) {
                val p = line.split("\t")
                if (p.size < 6) continue
                val c = java.net.HttpCookie(p[1], p[2])
                if (p[3].isNotEmpty()) c.domain = p[3]
                if (p[4].isNotEmpty()) c.path = p[4]
                c.secure = p[5] == "1"
                c.maxAge = 60L * 60 * 24 * 90
                cookieManager.cookieStore.add(URI(p[0]), c)
            }
        } catch (_: Exception) {}
        java.net.CookieHandler.setDefault(cookieManager)
    }

    private fun saveCookies() {
        try {
            val sb = StringBuilder()
            for (u in cookieManager.cookieStore.getURIs()) {
                for (c in cookieManager.cookieStore.get(u)) {
                    sb.append(u.toString()).append('\t').append(c.name).append('\t').append(c.value).append('\t')
                        .append(c.domain ?: "").append('\t').append(c.path ?: "").append('\t')
                        .append(if (c.secure) "1" else "0").append('\n')
                }
            }
            prefs.edit().putString("cookies", sb.toString()).apply()
        } catch (_: Exception) {}
    }

    // ---------- upstream HTTP ----------
    private class Resp(val conn: HttpURLConnection, val finalUrl: String)

    private fun open(
        url: String, method: String = "GET", body: ByteArray? = null,
        headers: Map<String, String> = emptyMap(), timeout: Int = 25000
    ): Resp {
        var cur = url
        var m = method
        var b = body
        for (i in 0..8) {
            val c = URL(cur).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = timeout
            c.readTimeout = timeout
            c.requestMethod = m
            c.setRequestProperty("User-Agent", UA)
            if (b != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (b != null) c.outputStream.use { it.write(b!!) }
            val code = c.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = c.getHeaderField("Location")
                if (loc != null) {
                    val nxt = URL(URL(cur), loc).toString()
                    val sameSite = URL(cur).host.removePrefix("www.") == URL(nxt).host.removePrefix("www.") && URL(cur).path == URL(nxt).path
                    cur = nxt
                    if (code != 307 && code != 308 && !(sameSite && m == "POST")) {
                        if (m != "HEAD") m = "GET"
                        b = null
                    }
                    c.disconnect()
                    continue
                }
            }
            saveCookies()
            return Resp(c, cur)
        }
        throw IOException("Too many redirects")
    }

    private fun htmlHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val h = HashMap<String, String>()
        h["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        h["Accept-Language"] = "en-US,en;q=0.9,fa;q=0.7"
        h["Referer"] = origin() + "/"
        h.putAll(extra)
        return h
    }

    private fun readResp(r: Resp): String {
        val raw = r.conn.inputStream.use { it.readBytes() }
        val ct = r.conn.contentType ?: ""
        var cs: Charset = Charsets.UTF_8
        Regex("""charset=([\w-]+)""", I).find(ct)?.let {
            try { cs = Charset.forName(it.groupValues[1]) } catch (_: Exception) {}
        }
        r.conn.disconnect()
        return String(raw, cs)
    }

    private fun getHtml(url: String): Pair<String, String> {
        // Upstream sometimes answers 404/5xx or drops the connection arbitrarily (host variant, load balancer, rate limit).
        // Retry the same URL once, then every other known host variant.
        val cands = ArrayList<String>()
        cands.add(url); cands.add(url)
        for (v in hostVariants(url)) if (v != url) cands.add(v)
        var last: Exception? = null
        for ((i, u) in cands.take(6).withIndex()) {
            try {
                val r = open(u, headers = htmlHeaders())
                val code = r.conn.responseCode
                if (code >= 400) {
                    val body = if (code == 404 || code == 410) "" else
                        r.conn.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                    r.conn.disconnect()
                    if (WebFetch.looksReal(body)) return Pair(body, r.finalUrl)
                    throw IOException("HTTP $code for $u")
                }
                return Pair(readResp(r), r.finalUrl)
            } catch (e: Exception) {
                last = e
                if (i < 5) try { Thread.sleep(350) } catch (_: Exception) {}
            }
        }
        throw last ?: IOException("Request failed")
    }

    private val htmlCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Pair<String, String>>>()
    private val netSem = java.util.concurrent.Semaphore(4)

    private fun getHtmlC(url: String, ttlMs: Long = 600000): Pair<String, String> {
        val now = System.currentTimeMillis()
        htmlCache[url]?.let { if (now - it.first < ttlMs) return it.second }
        val r: Pair<String, String>
        val disk = java.io.File(ctx.cacheDir, "pg_" + Integer.toHexString(url.hashCode()))
        netSem.acquire()
        try {
            r = try { getHtml(url) } catch (e: Exception) { WebFetch.get(ctx, url) ?: throw e }
            try { disk.writeText(r.second + "\n" + r.first) } catch (_: Exception) {}
        } catch (e: Exception) {
            if (!disk.exists()) throw e
            val s = disk.readText()
            return Pair(s.substringAfter('\n'), s.substringBefore('\n'))
        } finally {
            netSem.release()
        }
        if (htmlCache.size > 120) {
            htmlCache.entries.sortedBy { it.value.first }.take(40).forEach { htmlCache.remove(it.key) }
        }
        htmlCache[url] = Pair(now, r)
        return r
    }

    private fun isLoggedHtml(html: String) =
        html.contains("action=logout") && !html.contains("id=\"authform\"")

    private fun cleanText(s: String?): String {
        var t = (s ?: "").replace(Regex("<[^>]+>"), " ")
        t = HtmlCompat.fromHtml(t, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
        return t.replace(Regex("\\s+"), " ").trim()
    }

    // ---------- parsing ----------
    private fun obj(vararg p: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in p) o.put(k, v ?: JSONObject.NULL)
        return o
    }

    // ----- listing / card parsing (port of the newer server.py) -----
    private val rxLinkCard = Regex("""<a[^>]+href="(https?://(?:www\.)?daneshpaz\.top/(?:series/[^"']+|(?=\d{4,}/)[^"']+))"[^>]*>(.*?)</a>""", RI)
    private val rxBlock = Regex("""<(?:div|li|article)[^>]*class="[^"]*(?:item|post|card|movie|serial|film|slide|entry)[^"]*"[^>]*>(.*?)</(?:div|li|article)>""", RI)
    private val rxBlockHref = Regex("""href="(https?://(?:www\.)?daneshpaz\.top/[^"]+)"[^>]*""", I)
    private val rxHref3 = Regex("""href="(https?://(?:www\.)?daneshpaz\.top/(?:series/[^"/]+/?|[0-9]{4,}/[^"/]+/?))"[^>]*""", I)
    private val rxHeadAny = Regex("""<h[1-4][^>]*>(.*?)</h[1-4]>""", RI)
    private val rxHead23 = Regex("""<h[23][^>]*>(.*?)</h[23]>""", RI)
    private val rxAltAttr = Regex("""alt="([^"]+)"[^>]*""", I)
    private val rxTitleAttrI = Regex("""title="([^"]+)"[^>]*""", I)
    private val rxAnchorText = Regex("""<a[^>]*>([^<]{3,120})</a>""", I)
    private val rxDetailA = Regex("""/series/[^/]+${'$'}""")
    private val rxDetailB = Regex("""/\d{4,}/[^/]+${'$'}""")
    private val rxNumPath = Regex("""/\d{4,}/""")
    private val rxPrefix1 = Regex("""^(دانلود\s+فیلم\s+|دانلود\s+سریال\s+|دانلود\s+)""")
    private val rxSuffix1 = Regex("""\s*(فیلم|سریال)\s*${'$'}""")
    private val rxSrcset = Regex("""(?:data-srcset|srcset)="([^"\s]+)""", I)
    private val rxBgImg = Regex("""background-image\s*:\s*url\(([^)]+)\)""", I)
    private val rxSrcAttr = Regex("""<img[^>]+src="([^"]+)"[^>]*""", I)
    private val rxGenre2 = Regex("""href="(https://(?:www\.)?daneshpaz\.top/(?:genres|genre)/[^"]+)"[^>]*>(.*?)</a>""", RI)
    private val rxFacet = Regex("""href="(https?://(?:www\.)?daneshpaz\.top/(genres|genre|country|countries|release-year|collection|network)/[^"]+)"[^>]*>(.*?)</a>""", RI)
    private val rxGenreLink = Regex("""href="(https?://[^"]+/(?:genres|genre)/[^"]+)"[^>]*>(.*?)</a>""", RI)
    private val rxYearLink = Regex("""/release-year/(\d{4})""")
    private val rxYearTitle = Regex("""\b((?:19|20)\d{2})\b""")
    private val rxImdb = Regex("""(?:IMDb|IMDB|imdb)[^0-9]{0,40}(\d{1,2}(?:\.\d)?)""")
    private val rxRelStart = Regex("""<(?:div|section|ul|aside)[^>]*(?:class|id)="[^"]*(?:related|similar|suggest|yarpp)[^"]*"[^>]*>""", I)
    private val lazyAttrs = listOf("data-splide-lazy", "data-src", "data-lazy-src", "data-original", "data-lazy", "data-image", "data-bg", "data-back")
    private val listPrefixes = listOf("/genres/", "/genre/", "/country/", "/actors/", "/director/", "/release-year/",
        "/collection/", "/tag/", "/showall/", "/quality/", "/network/")
    private val listRoots = setOf("/series/", "/movies/", "/animation/", "/foreign-series/")

    private fun isListingUrl(url: String): Boolean {
        return try {
            val u = URI(url)
            val path = (u.rawPath ?: "").trimEnd('/') + "/"
            if (path in listRoots) return true
            for (pref in listPrefixes) if (path.startsWith(pref)) return true
            val q = u.rawQuery
            q != null && q.contains("s=")
        } catch (_: Exception) { false }
    }

    private fun isDetailUrl(url: String): Boolean {
        return try {
            val path = (URI(url).rawPath ?: "").trimEnd('/')
            rxDetailA.containsMatchIn(path) || rxDetailB.containsMatchIn(path)
        } catch (_: Exception) { false }
    }

    private fun normalizeImg(raw: String?): String? {
        if (raw == null) return null
        var u = raw.trim()
        if (u.isEmpty()) return null
        if (u.startsWith("//")) u = "https:$u"
        if (u.startsWith("/")) u = origin().trimEnd('/') + u
        if (u.startsWith("data:")) return null
        return u
    }

    private fun imgOk(u: String?): Boolean =
        u != null && !u.startsWith("data:") && !u.lowercase().endsWith(".svg") && !u.lowercase().contains("placeholder")

    private fun extractImg(block: String?): String? {
        if (block.isNullOrEmpty()) return null
        for (attr in lazyAttrs) {
            val m = Regex("<img[^>]+" + attr + "=\"([^\"]+)\"[^>]*", I).find(block)
            if (m != null) {
                val u = normalizeImg(m.groupValues[1])
                if (imgOk(u)) return u
            }
        }
        rxSrcAttr.find(block)?.let {
            val u = normalizeImg(it.groupValues[1])
            if (imgOk(u)) return u
        }
        rxSrcset.find(block)?.let {
            val u = normalizeImg(it.groupValues[1])
            if (u != null && !u.startsWith("data:")) return u
        }
        rxBgImg.find(block)?.let {
            val u = normalizeImg(it.groupValues[1].trim().trim('\'', '"'))
            if (u != null && !u.startsWith("data:")) return u
        }
        return null
    }

    private fun parseCardsLegacy(html: String): JSONArray {
        val items = JSONArray()
        val seen = HashSet<String>()
        val skip = listOf("/profile", "/login", "/register", "/contact", "#", "javascript:")

        fun add(rawUrl: String, rawTitle: String?, poster: String?, kindIn: String) {
            val url = rawUrl.trimEnd('/')
            if (url.isEmpty() || url in seen) return
            if (skip.any { url.contains(it) }) return
            var title = cleanText(rawTitle ?: "")
            title = rxPrefix1.replaceFirst(title, "").trim()
            title = rxSuffix1.replaceFirst(title, "").trim()
            if (title.length < 2) return
            var kind = kindIn
            if (isListingUrl(url)) kind = "list"
            seen.add(url)
            items.put(obj("title" to title, "url" to url, "poster" to normalizeImg(poster), "type" to kind))
        }

        fun kindOf(url: String, listFallback: Boolean): String =
            if (url.contains("/series/")) "series"
            else if (rxNumPath.containsMatchIn(url)) "movie"
            else if (listFallback) "list" else "movie"

        // Strategy 1: anchors that wrap a card
        for (m in rxLinkCard.findAll(html)) {
            val url = m.groupValues[1]
            val inner = m.groupValues[2]
            if (!isDetailUrl(url) && !isListingUrl(url)) {
                val pth = try { URI(url).rawPath ?: "" } catch (_: Exception) { "" }
                if (!Regex("""/(series|movies)/?${'$'}""").containsMatchIn(pth)) continue
            }
            var img = extractImg(inner)
            var title = rxTitleAttrI.find(m.value)?.groupValues?.get(1) ?: ""
            if (title.isEmpty()) title = rxHeadAny.find(inner)?.groupValues?.get(1) ?: ""
            if (title.isEmpty()) title = rxAltAttr.find(inner)?.groupValues?.get(1) ?: ""
            if (title.isEmpty()) title = inner
            if (img == null || cleanText(title).length < 2) {
                val around = html.substring(maxOf(0, m.range.first - 1500), minOf(html.length, m.range.last + 1 + 1500))
                if (img == null) img = extractImg(around)
                if (cleanText(title).length < 2) {
                    title = rxHeadAny.find(around)?.groupValues?.get(1) ?: title
                    if (cleanText(title).length < 2) title = rxAltAttr.find(around)?.groupValues?.get(1) ?: title
                }
            }
            add(url, title, img, kindOf(url, true))
        }

        // Strategy 2: item/post/card blocks
        if (items.length() < 6) {
            for (m in rxBlock.findAll(html)) {
                val block = m.groupValues[1]
                val um = rxBlockHref.find(block) ?: continue
                val url = um.groupValues[1]
                if (!(isDetailUrl(url) || isListingUrl(url))) continue
                val img = extractImg(block)
                var title = rxHeadAny.find(block)?.groupValues?.get(1) ?: ""
                if (title.isEmpty()) title = rxTitleAttrI.find(block)?.groupValues?.get(1) ?: ""
                if (title.isEmpty()) title = rxAnchorText.find(block)?.groupValues?.get(1) ?: ""
                add(url, title, img, kindOf(url, true))
            }
        }

        // Strategy 3: bare detail links, pair with nearby title / image
        if (items.length() < 6) {
            for (m in rxHref3.findAll(html)) {
                val url = m.groupValues[1]
                if (!isDetailUrl(url)) continue
                if (url.trimEnd('/') in seen) continue
                val around = html.substring(maxOf(0, m.range.first - 1000), minOf(html.length, m.range.last + 1 + 500))
                val img = extractImg(around)
                var title = ""
                val esc = Regex.escape(url)
                var tm = Regex("href=\"" + esc + "\"[^>]*title=\"([^\"]+)\"", I).find(html)
                if (tm == null) tm = Regex("title=\"([^\"]+)\"[^>]*href=\"" + esc + "\"", I).find(html)
                if (tm != null) title = tm.groupValues[1]
                if (title.isEmpty()) title = rxHead23.find(around)?.groupValues?.get(1) ?: ""
                if (title.isEmpty()) title = url.trimEnd('/').substringAfterLast('/').replace('-', ' ').trim()
                add(url, title, img, if (url.contains("/series/")) "series" else "movie")
            }
        }

        val out = JSONArray()
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            if (o.getString("title").length >= 2) out.put(o)
        }
        return out
    }

    // ===== real-site parsing (film2media WordPress theme) =====
    private val rxEntry = Regex("""<article class="entry">(.*?)</article>""", RI)
    private val rxEntryHref = Regex("""<a href="([^"]+)"[^>]*class="stretched-link[^>]*>""", RI)
    private val rxEntryTitle = Regex("""<h2 class="entry-title">(.*?)</h2>""", RI)
    private val rxEntryImg = Regex("""<img[^>]+src="([^"]+)"[^>]*""", RI)
    private val rxEntryNote = Regex("""<p class="text-center text-muted[^"]*">(.*?)</p>""", RI)
    private val rxEntryRating = Regex("""<strong class="fw-500 fsz-16">([\d.]+)</strong>""")
    private val rxEntryYear = Regex("""#icon-calendar"></use></svg>\s*(\d{4})""")
    private val rxEntryGenre = Regex("""<a href="[^"]*/genres/([^/"]+)/[^"]*"[^>]*rel="category tag"[^>]*>([^<]+)</a>""", I)
    private val rxThumbSize = Regex("""-\d+x\d+(?=\.\w+${'$'})""")
    private val rxSection = Regex("""<section id="([^"]*)" class="list-section[^"]*"[^>]*>(.*?)</section>""", RI)
    private val rxSecTitle = Regex("""<p id="[^"]*-title"[^>]*>(.*?)</p>""", RI)
    private val rxSeeAll = Regex("""<a href="([^"]+)" class="btn btn-sm btn-outline btn-toPrimary">""")
    private val rxHeroSlide = Regex("""<li class="splide__slide[^"]*" id="suggested-movies-mobile-slide\d+".*?</li>""", RI)
    private val rxHeroImg = Regex("""<img[^>]*(?:data-splide-lazy|src)="(https?://[^"]+)"[^>]*""", I)
    private val rxHeroTitle = Regex("""<h2 class="fsz-30[^"]*">(.*?)</h2>""", RI)
    private val rxHeroRating = Regex("""<strong>([\d.]+)</strong>""")
    private val rxHeroYear = Regex("""gap-05">\s*(\d{4})\s*</span>""")
    private val rxMenuLi = Regex("""<li><a href="([^"]+)">([^<]*)</a>(?:\s*\((\d+)\))?""")
    private val rxZwnj = Regex("[\u200c\u200b\u200d\u00a0 ]")

    private fun absUrl(u: String): String {
        if (u.startsWith("http")) return u
        if (u.startsWith("//")) return "https:$u"
        if (u.startsWith("/")) return origin().trimEnd('/') + u
        return u
    }

    private fun normFa(s: String): String =
        s.replace('\u064a', '\u06cc').replace('\u0643', '\u06a9').replace(rxZwnj, "")

    private val sectionDict: Map<String, String> by lazy {
        mapOf(
            "فیلم‌های به روز شده" to "Updated Movies",
            "سریال‌های به روز شده" to "Updated Series",
            "سریال‌های جهانی" to "International Series",
            "سریال‌های کره‌ای" to "Korean Series",
            "سریال‌های ترکی" to "Turkish Series",
            "انیمه" to "Anime",
            "سریال‌های چینی" to "Chinese Series",
            "فیلم‌های دوبله فارسی" to "Persian Dubbed Movies",
            "بزودی" to "Coming Soon",
            "باکس آفیس" to "Box Office",
            "250 فیلم برتر" to "Top 250 Movies",
            "250 سریال برتر" to "Top 250 Series"
        ).mapKeys { normFa(it.key) }
    }

    private fun translateSection(fa: String): String {
        val k = normFa(fa)
        sectionDict[k]?.let { return it }
        val yr = Regex("""\d{4}""").find(k)?.value
        if (k.startsWith(normFa("برترین فیلم")) && yr != null) return "Top Movies of $yr"
        if (k.startsWith(normFa("برترین سریال")) && yr != null) return "Top Series of $yr"
        return fa
    }

    private fun slugTitle(url: String): String {
        val slug = Regex("""/genres/([^/?]+)""").find(url)?.groupValues?.get(1) ?: return ""
        return slug.split('-', '_').filter { it.isNotEmpty() }.joinToString(" ") { w ->
            when (w.lowercase()) {
                "tv" -> "TV"
                "diy" -> "DIY"
                else -> w.replaceFirstChar { c -> c.uppercase() }
            }
        }
    }

    private fun entryItem(b: String): JSONObject? {
        val href = rxEntryHref.find(b)?.groupValues?.get(1) ?: return null
        val url = absUrl(href).trimEnd('/')
        if (url.isEmpty()) return null
        val title = cleanText(rxEntryTitle.find(b)?.groupValues?.get(1) ?: "")
        if (title.length < 2) return null
        val poster = normalizeImg(rxEntryImg.find(b)?.groupValues?.get(1))
        val hd = poster?.replace(rxThumbSize, "")
        val genres = JSONArray()
        for (g in rxEntryGenre.findAll(b)) genres.put(g.groupValues[1])
        val note = rxEntryNote.find(b)?.let { cleanText(it.groupValues[1]) } ?: ""
        return obj(
            "title" to title, "url" to url, "poster" to poster, "poster_hd" to hd,
            "type" to if (url.contains("/series/")) "series" else "movie",
            "year" to (rxEntryYear.find(b)?.groupValues?.get(1) ?: rxYearTitle.find(title)?.groupValues?.get(1)),
            "rating" to rxEntryRating.find(b)?.groupValues?.get(1),
            "dub" to b.contains("title=\"دوبله فارسی\""),
            "sub" to b.contains("title=\"زیرنویس چسبیده\""),
            "note" to note, "g" to genres
        )
    }

    private fun parseCards(html: String): JSONArray {
        val items = JSONArray()
        val seen = HashSet<String>()
        for (m in rxEntry.findAll(html)) {
            val o = entryItem(m.groupValues[1]) ?: continue
            if (seen.add(o.getString("url"))) items.put(o)
        }
        return if (items.length() > 0) items else parseCardsLegacy(html)
    }

    private fun parseHero(html: String): JSONArray {
        val out = JSONArray()
        val seen = HashSet<String>()
        for (m in rxHeroSlide.findAll(html)) {
            val b = m.value
            val href = rxEntryHref.find(b)?.groupValues?.get(1) ?: continue
            val url = absUrl(href).trimEnd('/')
            val title = cleanText(rxHeroTitle.find(b)?.groupValues?.get(1) ?: "")
            if (title.length < 2 || !seen.add(url)) continue
            val img = rxHeroImg.find(b)?.groupValues?.get(1)
            out.put(obj(
                "title" to title, "url" to url, "poster" to img, "poster_hd" to img,
                "type" to if (url.contains("/series/")) "series" else "movie",
                "year" to rxHeroYear.find(b)?.groupValues?.get(1),
                "rating" to rxHeroRating.find(b)?.groupValues?.get(1),
                "dub" to false, "sub" to false, "note" to "", "g" to JSONArray()
            ))
        }
        return out
    }

    private fun menuGroup(html: String, id: String, series: Boolean): JSONArray {
        val out = JSONArray()
        val m = Regex("id=\"" + id + "\"><ul class=\"list\">(.*?)</ul>", RI).find(html) ?: return out
        val rows = ArrayList<JSONObject>()
        for (li in rxMenuLi.findAll(m.groupValues[1])) {
            val url = li.groupValues[1]
            val slug = Regex("""/genres/([^/?]+)""").find(url)?.groupValues?.get(1) ?: ""
            if (slug.isEmpty() || slug == "adult") continue
            rows.add(obj("title" to slugTitle(url), "fa" to cleanText(li.groupValues[2]), "slug" to slug,
                "url" to url, "count" to (li.groupValues[3].toIntOrNull() ?: 0)))
        }
        rows.sortByDescending { it.optInt("count", 0) }
        for (r in rows) out.put(r)
        return out
    }

    private fun parseMenuCharts(html: String): JSONArray {
        val out = JSONArray()
        for (li in rxMenuLi.findAll(html)) {
            val url = li.groupValues[1]
            val tail = url.trimEnd('/').substringAfterLast('/')
            val t = when (tail) {
                "boxoffice" -> "Box Office"
                "250tmdb" -> "Top 250 Movies"
                "250tsdb" -> "Top 250 Series"
                else -> ""
            }
            if (t.isNotEmpty() && (0 until out.length()).none { out.getJSONObject(it).getString("url") == url }) {
                out.put(obj("title" to t, "url" to url))
            }
        }
        return out
    }

    private fun pageUrl(url: String, page: Int): String {
        if (page <= 1) return url
        val qi = url.indexOf('?')
        val base = if (qi >= 0) url.substring(0, qi) else url
        val q = if (qi >= 0) url.substring(qi) else ""
        if (q.contains("s=")) return "$url&paged=$page"
        return base.trimEnd('/') + "/page/" + page + "/" + q
    }

    private val spamPhrases: List<String> by lazy {
        listOf(
            "دانلود فیلم بدون سانسور", "دانلود رایگان فیلم", "دانلود فیلم با زیرنویس فارسی چسبیده",
            "پخش آنلاین فیلم و سریال", "دانلود سریال بدون سانسور", "دانلود فیلم جدید", "دانلود فیلم",
            "فیلم جدید", "فیلم 2 مدیا", "فیلم تو مدیا", "دانلود سریال", "پخش آنلاین سریال",
            "دانلود رایگان سریال", "دانلود انیمیشن", "Film2Media"
        ).map { it.replace('\u064a', '\u06cc').replace('\u0643', '\u06a9') }.sortedByDescending { it.length }
    }

    private fun cleanDesc(raw: String): String {
        var t = raw.replace('\u064a', '\u06cc').replace('\u0643', '\u06a9')
        for (p in spamPhrases) t = t.replace(p, " ")
        t = t.replace(Regex("""(?:\s*[,،|]\s*)+"""), ", ")
        t = t.trim().trim(',', '،', '|', ' ', '-', '–')
        t = t.replace(Regex("""\s+"""), " ")
        return if (t.length < 3) "" else t
    }

    private fun extractMkvs(html: String): List<String> {
        val text = html.replace("&amp;", "&")
        val out = LinkedHashSet<String>()
        for (m in rxMkv.findAll(text)) {
            out.add(m.value.replace("&#13;&#10;", "").replace("&#13;", "").replace("&#10;", "").trim())
        }
        return out.toList()
    }

    private class Qual(val quality: String, val url: String, val tag: String, val name: String)

    private fun qualityOf(tag: String): String = rxQuality.find(tag)?.let { it.groupValues[1] + "p" } ?: "other"

    private fun num(s: String): Int = Regex("""(\d+)""").find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun qJson(q: Qual) = obj("quality" to q.quality, "url" to q.url, "tag" to q.tag, "name" to q.name)

    private fun parseDetails(html: String, pageUrl: String): JSONObject {
        var title = rxH1.find(html)?.let { cleanText(it.groupValues[1]) } ?: ""
        if (title.isEmpty()) title = rxTitleTag.find(html)?.let { cleanText(it.groupValues[1]).split("|")[0].trim() } ?: ""
        var poster = rxOgImage.find(html)?.groupValues?.get(1)
        if (poster == null) poster = rxPosterDiv.find(html)?.groupValues?.get(1)
        var desc = cleanDesc(rxOgDesc.find(html)?.let { cleanText(it.groupValues[1]) } ?: "")
        if (desc.length < 12) desc = cleanDesc(rxDescDiv.find(html)?.let { cleanText(it.groupValues[1]).take(600) } ?: "")

        val subs = LinkedHashSet<String>()
        for (m in rxSub.findAll(html.replace("&amp;", "&"))) subs.add(m.value.replace("&#13;&#10;", "").trim())

        val qorder = mapOf("2160p" to 0, "1080p" to 1, "720p" to 2, "480p" to 3, "other" to 9)
        val epMap = LinkedHashMap<String, Triple<String, String, MutableList<Qual>>>()
        val movies = ArrayList<Qual>()

        for (u in extractMkvs(html)) {
            var f = u.substringAfterLast('/').substringBefore('?')
            val name = f
            if (f.lowercase().endsWith(".mkv")) f = f.dropLast(4)
            val m = rxEp.matchEntire(f)
            if (m == null) {
                movies.add(Qual(qualityOf(f), u, f, name))
            } else {
                val season = "S" + m.groupValues[2]
                val ep = "E" + m.groupValues[3] + m.groupValues[4]
                val tag = m.groupValues[5]
                val key = "$season|$ep"
                val entry = epMap.getOrPut(key) { Triple(season, ep, ArrayList()) }
                entry.third.add(Qual(qualityOf(tag), u, tag, name))
            }
        }

        val epList = epMap.values.sortedWith(compareBy<Triple<String, String, MutableList<Qual>>>({ num(it.first) }, { num(it.second) }))
        val epsJson = JSONArray()
        for (e in epList) {
            val sorted = e.third.sortedWith(compareBy<Qual>({ qorder[it.quality] ?: 5 }, { it.tag }))
            val seenQ = HashSet<String>()
            val qa = JSONArray()
            for (q in sorted) {
                if (!seenQ.add(q.quality + "|" + q.tag)) continue
                qa.put(qJson(q))
            }
            epsJson.put(obj("season" to e.first, "episode" to e.second, "qualities" to qa))
        }

        val mSeen = HashSet<String>()
        val mq = JSONArray()
        for (q in movies.sortedWith(compareBy<Qual>({ qorder[it.quality] ?: 5 }, { it.tag }))) {
            if (!mSeen.add(q.quality + "|" + q.tag)) continue
            mq.put(qJson(q))
        }

        // genres / year / rating / related (best effort, depends on the site markup)
        val h1i = rxH1.find(html)?.range?.first ?: 0
        val win = html.substring(h1i, minOf(html.length, h1i + 8000))
        val genres = JSONArray()
        val gSeen = HashSet<String>()
        for (m in rxGenreLink.findAll(win)) {
            val gu = m.groupValues[1]
            val gn = cleanText(m.groupValues[2])
            if (gn.isEmpty() || gn.length > 30 || !gSeen.add(gu)) continue
            genres.put(obj("title" to gn, "url" to gu))
        }
        if (genres.length() > 8) {
            while (genres.length() > 0) genres.remove(0)
        }
        var year: String? = rxYearLink.find(win)?.groupValues?.get(1)
        if (year == null) year = rxYearTitle.find(title)?.groupValues?.get(1)
        var rating: String? = null
        rxImdb.find(cleanText(win))?.let {
            val v = it.groupValues[1].toDoubleOrNull()
            if (v != null && v >= 1.0 && v <= 10.0) rating = it.groupValues[1]
        }
        val related = JSONArray()
        rxRelStart.find(html)?.let { rm ->
            val block = html.substring(rm.range.first, minOf(html.length, rm.range.first + 15000))
            val self = pageUrl.trimEnd('/')
            val rc = parseCards(block)
            for (i in 0 until rc.length()) {
                val o = rc.getJSONObject(i)
                if (o.getString("type") == "list" || o.getString("url") == self) continue
                if (related.length() < 12) related.put(o)
            }
        }

        return obj(
            "title" to title, "poster" to poster, "description" to desc, "url" to pageUrl,
            "type" to if (epsJson.length() > 0) "series" else "movie",
            "episodes" to epsJson, "movie_qualities" to mq, "subtitles" to JSONArray(subs.toList()),
            "genres" to genres, "year" to year, "rating" to rating, "related" to related
        )
    }

    private fun resolveFinal(url: String): String {
        try {
            val r = open(url, "HEAD", timeout = 15000)
            r.conn.disconnect()
            return r.finalUrl
        } catch (_: Exception) {}
        try {
            val r = open(url, headers = mapOf("Range" to "bytes=0-0"), timeout = 15000)
            r.conn.disconnect()
            return r.finalUrl
        } catch (_: Exception) {}
        return url
    }

    // ---------- tiny HTTP server ----------
    private fun readLine(ins: InputStream): String? {
        val bo = ByteArrayOutputStream()
        while (true) {
            val b = ins.read()
            if (b < 0) return if (bo.size() == 0) null else bo.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) bo.write(b)
        }
        return bo.toString("ISO-8859-1")
    }

    private fun readFully(ins: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"; 204 -> "No Content"; 206 -> "Partial Content"; 400 -> "Bad Request"
        403 -> "Forbidden"; 404 -> "Not Found"; 416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"; 502 -> "Bad Gateway"; else -> "Status"
    }

    private fun send(out: OutputStream, code: Int, body: ByteArray, ctype: String, cache: String = "no-store") {
        val head = "HTTP/1.1 $code ${reason(code)}\r\nContent-Type: $ctype\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: $cache\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun sendJson(out: OutputStream, code: Int, o: Any) =
        send(out, code, o.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")

    private fun handle(s: Socket) {
        try {
            s.use {
                s.soTimeout = 120000
                val ins = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                val reqLine = readLine(ins) ?: return
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val target = parts[1]
                val headers = HashMap<String, String>()
                while (true) {
                    val l = readLine(ins) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(len)
                if (len > 0) readFully(ins, body)
                try {
                    route(method, target, headers, body, out)
                } catch (e: Exception) {
                    try { sendJson(out, 500, obj("error" to (e.message ?: e.toString()))) } catch (_: Exception) {}
                }
                try { out.flush() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun parseQuery(q: String?): Map<String, String> {
        val m = HashMap<String, String>()
        if (q.isNullOrEmpty()) return m
        for (kv in q.split("&")) {
            if (kv.isEmpty()) continue
            val i = kv.indexOf('=')
            val k = if (i >= 0) kv.substring(0, i) else kv
            val v = if (i >= 0) kv.substring(i + 1) else ""
            try { m[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8") } catch (_: Exception) {}
        }
        return m
    }

    private fun form(map: Map<String, String>): ByteArray =
        map.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
            .toByteArray()

    private fun route(method: String, target: String, headers: Map<String, String>, body: ByteArray, out: OutputStream) {
        if (method == "OPTIONS") {
            out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray()); return
        }
        val qi = target.indexOf('?')
        val path = if (qi >= 0) target.substring(0, qi) else target
        val qs = parseQuery(if (qi >= 0) target.substring(qi + 1) else null)

        if (method == "POST") {
            routePost(path, headers, body, out); return
        }

        when (path) {
            "/api/status" -> {
                var logged = false
                try {
                    val (html, fin) = getHtml(origin() + "/profile/")
                    logged = isLoggedHtml(html)
                    updateOriginFrom(fin)
                } catch (_: Exception) {}
                sendJson(out, 200, obj("ok" to true, "logged_in" to logged, "origin" to origin(), "username" to username()))
            }
            "/api/bases" -> sendJson(out, 200, obj("ok" to true, "bases" to JSONArray(bases()), "active" to origin(), "default" to DEFAULT_ORIGIN))
            "/api/captcha" -> {
                val data = synchronized(lock) { fetchCaptchaBytes() }
                send(out, 200, data, "image/png")
            }
            "/api/creds" -> {
                sendJson(out, 200, obj("ok" to true, "username" to Creds.user(ctx), "has_pass" to Creds.hasPass(ctx), "auto" to Creds.auto(ctx)))
            }
            "/api/home" -> {
                val (html, _) = getHtmlC(origin() + "/")
                val sections = JSONArray()
                val cats = JSONArray()
                for (m in rxSection.findAll(html)) {
                    val body = m.groupValues[2]
                    val items = parseCards(body)
                    if (items.length() == 0) continue
                    val fa = rxSecTitle.find(body)?.let { cleanText(it.groupValues[1]) } ?: ""
                    val see = rxSeeAll.find(body)?.groupValues?.get(1)?.let { absUrl(it) }
                    val en = translateSection(fa)
                    sections.put(obj("id" to m.groupValues[1], "title" to en, "title_fa" to fa, "items" to items, "page_url" to see))
                    if (see != null && see.contains("/category/")) cats.put(obj("title" to en, "url" to see))
                }
                if (sections.length() == 0) {
                    val all = parseCards(html)
                    val head = JSONArray()
                    for (i in 0 until minOf(30, all.length())) head.put(all.get(i))
                    if (head.length() > 0) sections.put(obj("id" to "featured", "title" to "Featured", "title_fa" to "", "items" to head, "page_url" to null))
                }
                val facets = JSONObject()
                facets.put("genres_movie", menuGroup(html, "menuscanvas_movie_ganers", false))
                facets.put("genres_series", menuGroup(html, "menuscanvas_series_ganers", true))
                facets.put("charts", parseMenuCharts(html))
                facets.put("categories", cats)
                sendJson(out, 200, obj("ok" to true, "hero" to parseHero(html), "sections" to sections, "facets" to facets))
            }
            "/api/list" -> {
                val url = qs["url"] ?: ""
                val page = qs["page"] ?: "1"
                if (url.isEmpty()) return sendJson(out, 400, obj("error" to "url required"))
                val fetch = pageUrl(url, page.toIntOrNull() ?: 1)
                val (html, _) = getHtmlC(fetch)
                val maxPage = Regex("""/page/(\d+)/""").findAll(html).map { it.groupValues[1].toInt() }.maxOrNull() ?: 0
                sendJson(out, 200, obj("ok" to true, "items" to parseCards(html), "page" to (page.toIntOrNull() ?: 1), "pages" to maxPage))
            }
            "/api/search" -> {
                val q = qs["q"] ?: ""
                if (q.isEmpty()) return sendJson(out, 200, obj("ok" to true, "items" to JSONArray()))
                val enc = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
                val urls = listOf(
                    origin() + "/?s=" + enc + "&post_type=series",
                    origin() + "/?s=" + enc + "&post_type=post",
                    origin() + "/?s=" + enc
                )
                val merged = JSONArray()
                val seenU = HashSet<String>()
                for (su in urls) {
                    try {
                        val (h, _) = getHtmlC(su, 120000)
                        val found = parseCards(h)
                        for (i in 0 until found.length()) {
                            val o = found.getJSONObject(i)
                            if (seenU.add(o.optString("url", ""))) merged.put(o)
                        }
                    } catch (_: Exception) {}
                }
                sendJson(out, 200, obj("ok" to true, "items" to merged, "q" to q))
            }
            "/api/details" -> {
                val url = qs["url"] ?: ""
                if (url.isEmpty()) return sendJson(out, 400, obj("error" to "url required"))
                val (html, fin) = getHtmlC(url, 300000)
                sendJson(out, 200, obj("ok" to true, "details" to parseDetails(html, fin)))
            }
            "/api/resolve" -> {
                val url = qs["url"] ?: ""
                if (url.isEmpty()) return sendJson(out, 400, obj("error" to "url required"))
                sendJson(out, 200, obj("ok" to true, "url" to resolveFinal(url)))
            }
            "/api/size" -> {
                val r = open(qs["url"] ?: "", "HEAD", headers = mapOf("Referer" to origin() + "/", "Accept-Encoding" to "identity"), timeout = 15000)
                val n = if (r.conn.responseCode < 400) r.conn.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L else 0L
                r.conn.disconnect()
                sendJson(out, 200, obj("size" to n))
            }
            "/api/account" -> {
                var logged = false
                var uname = ""
                try {
                    val (html, _) = getHtml(origin() + "/profile/")
                    logged = isLoggedHtml(html)
                    rxUser.find(html)?.let { uname = cleanText(it.groupValues[1]) }
                } catch (_: Exception) {}
                if (uname.isEmpty()) uname = username()
                sendJson(out, 200, obj("ok" to true, "logged_in" to logged, "origin" to origin(),
                    "profile" to obj("username" to uname)))
            }
            "/api/img" -> {
                val url = qs["url"] ?: ""
                if (url.isEmpty()) return sendJson(out, 400, obj("error" to "url required"))
                val pic = java.io.File(ctx.cacheDir, "img_" + Integer.toHexString(url.hashCode()))
                if (pic.exists()) return send(out, 200, pic.readBytes(), "image/jpeg", "public, max-age=86400")
                val res: Pair<ByteArray, String> = try {
                    val r = open(url, headers = mapOf("Referer" to origin() + "/", "Accept" to "image/*,*/*;q=0.8"), timeout = 20000)
                    if (r.conn.responseCode >= 400) throw IOException("status " + r.conn.responseCode)
                    val ct = r.conn.contentType ?: "image/jpeg"
                    val bytes = r.conn.inputStream.use { it.readBytes() }
                    r.conn.disconnect()
                    Pair(bytes, ct)
                } catch (e: Exception) {
                    return sendJson(out, 502, obj("error" to (e.message ?: "image error")))
                }
                try { pic.writeBytes(res.first) } catch (_: Exception) {}
                send(out, 200, res.first, res.second, "public, max-age=86400")
            }
            "/api/stream" -> stream(qs["url"] ?: "", headers, out)
            else -> serveStatic(path, out)
        }
    }

    private fun stream(url: String, headers: Map<String, String>, out: OutputStream) {
        if (url.isEmpty()) return sendJson(out, 400, obj("error" to "url required"))
        val h = HashMap<String, String>()
        h["Referer"] = origin() + "/"
        h["Accept-Encoding"] = "identity"
        headers["range"]?.let { h["Range"] = it }
        val r = try {
            open(url, headers = h, timeout = 30000)
        } catch (e: Exception) {
            return sendJson(out, 502, obj("error" to ("upstream error: " + e.message)))
        }
        val c = r.conn
        val code = c.responseCode
        if (code >= 400) {
            c.disconnect()
            return sendJson(out, 502, obj("error" to "upstream status $code"))
        }
        val sb = StringBuilder("HTTP/1.1 $code ${reason(code)}\r\n")
        for (n in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified")) {
            c.getHeaderField(n)?.let { sb.append(n).append(": ").append(it).append("\r\n") }
        }
        if (c.getHeaderField("Accept-Ranges") == null) sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Connection: close\r\n\r\n")
        try {
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            c.inputStream.use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            out.flush()
        } catch (_: Exception) {
            // client closed (seek / stop) — normal
        } finally {
            try { c.disconnect() } catch (_: Exception) {}
        }
    }

    // ===== login helpers (shared by manual and automatic sign-in) =====
    private fun parseLoginTokens(html: String) {
        var sub = ""
        rxAuthBtn.find(html)?.let { b -> rxValue.find(b.value)?.let { sub = it.groupValues[1] } }
        val nat = rxNative.find(html)?.groupValues?.get(1) ?: ""
        prefs.edit().putString("login_sub", sub.ifEmpty { "cef2331adf" }).putString("login_nat", nat).apply()
    }

    private fun fetchCaptchaBytes(): ByteArray {
        val (html, fin) = getHtml(origin() + "/profile/")
        updateOriginFrom(fin)
        parseLoginTokens(html)
        val r = open(origin() + "/captcha.php?w=150&h=50", headers = mapOf("Referer" to origin() + "/profile/"))
        val bytes = r.conn.inputStream.use { it.readBytes() }
        r.conn.disconnect()
        saveCookies()
        return bytes
    }

    private fun doLogin(username: String, password: String, captcha: String): Pair<Boolean, String> {
        val sub = prefs.getString("login_sub", null)?.takeIf { it.isNotEmpty() } ?: "cef2331adf"
        val nat = prefs.getString("login_nat", "") ?: ""
        val f = linkedMapOf(
            "username" to username, "password" to password,
            "challenge_captcha" to captcha, "native" to nat, "submit" to sub
        )
        val r = open(origin() + "/profile/", "POST", form(f), htmlHeaders(mapOf("Referer" to origin() + "/profile/")))
        val html = readResp(r)
        saveCookies()
        if (isLoggedHtml(html)) return Pair(true, "")
        val msg = rxAlert.find(html)?.let { cleanText(it.groupValues[1]) } ?: ""
        return Pair(false, msg)
    }

    class AutoResult(val ok: Boolean, val log: List<String>)

    fun autoLogin(maxAttempts: Int): Boolean = autoLoginDetailed(maxAttempts).ok

    fun autoLoginDetailed(maxAttempts: Int): AutoResult {
        val log = ArrayList<String>()
        val u = Creds.user(ctx)
        val p = Creds.pass(ctx)
        if (u.isEmpty() || p == null) return AutoResult(false, listOf("No saved username/password"))
        synchronized(lock) {
            for (i in 1..maxAttempts) {
                try {
                    val (html, fin) = getHtml(origin() + "/profile/")
                    updateOriginFrom(fin)
                    if (isLoggedHtml(html)) {
                        log.add("Already signed in")
                        return AutoResult(true, log)
                    }
                    val png = fetchCaptchaBytes()
                    val r = CaptchaSolver.solve(png)
                    val guess = r.text
                    if (guess == null) {
                        log.add("#$i couldn't read the captcha (${r.log})")
                        continue
                    }
                    val saved = prefs.getString("cap_fmt", "latin") ?: "latin"
                    val other = if (saved == "latin") "fa" else "latin"
                    val fmt = if (((i + 1) / 2) % 2 == 1) saved else other
                    val sent = if (fmt == "fa") CaptchaSolver.toPersianDigits(guess) else guess
                    val (ok, _) = doLogin(u, p, sent)
                    log.add("#$i read $guess ($fmt digits) -> " + (if (ok) "accepted" else "rejected"))
                    if (ok) {
                        prefs.edit().putString("cap_fmt", fmt).putString("username", u).apply()
                        return AutoResult(true, log)
                    }
                } catch (e: Exception) {
                    log.add("#$i error: ${e.message}")
                    try { Thread.sleep(1500) } catch (_: InterruptedException) {}
                }
            }
        }
        return AutoResult(false, log)
    }

    private fun startWatchdog(ss: ServerSocket) {
        val t = Thread {
            try { Thread.sleep(4000) } catch (_: Exception) {}
            while (!ss.isClosed) {
                try {
                    val (html, _) = getHtml(origin() + "/profile/")
                    if (!isLoggedHtml(html) && Creds.auto(ctx)) {
                        if (autoLogin(10)) htmlCache.clear()
                    }
                } catch (_: Exception) {
                }
                try { Thread.sleep(4 * 60 * 1000L) } catch (_: Exception) { break }
            }
        }
        t.isDaemon = true
        t.start()
    }

    private fun routePost(path: String, headers: Map<String, String>, body: ByteArray, out: OutputStream) {
        val text = String(body, Charsets.UTF_8)
        val data = HashMap<String, String>()
        if ((headers["content-type"] ?: "").contains("application/json")) {
            try {
                val j = JSONObject(text)
                for (k in j.keys()) data[k] = j.optString(k, "")
            } catch (_: Exception) {}
        } else {
            data.putAll(parseQuery(text))
        }

        when (path) {
            "/api/login" -> {
                val username = (data["username"] ?: "").trim()
                val password = data["password"] ?: ""
                val captcha = (data["captcha"] ?: "").trim()
                if (username.isEmpty() || password.isEmpty() || captcha.isEmpty())
                    return sendJson(out, 400, obj("ok" to false, "error" to "username,password,captcha required"))
                synchronized(lock) {
                    val (ok, msg) = doLogin(username, password, captcha)
                    if (ok) {
                        htmlCache.clear()
                        val fmt = if (captcha.any { it in '\u06F0'..'\u06F9' }) "fa" else "latin"
                        prefs.edit().putString("username", username).putString("cap_fmt", fmt).apply()
                        return sendJson(out, 200, obj("ok" to true, "logged_in" to true))
                    }
                    return sendJson(out, 200, obj("ok" to false, "logged_in" to false,
                        "error" to msg.ifEmpty { "Login failed (wrong captcha or credentials)" }))
                }
            }
            "/api/bases" -> {
                val act = data["action"] ?: ""
                val u = normBase(data["url"] ?: "")
                val l = bases().toMutableList()
                when (act) {
                    "add" -> {
                        if (u.isEmpty()) return sendJson(out, 400, obj("ok" to false, "error" to "Enter a valid URL"))
                        if (!l.contains(u)) l.add(u)
                        saveBases(l)
                        prefs.edit().putString("active_base", u).remove("resolved").apply()
                        htmlCache.clear()
                    }
                    "select" -> if (u.isNotEmpty() && l.contains(u)) { prefs.edit().putString("active_base", u).remove("resolved").apply(); htmlCache.clear() }
                    "remove" -> if (u != DEFAULT_ORIGIN) {
                        l.remove(u); saveBases(l)
                        if (activeBase() == u) prefs.edit().putString("active_base", DEFAULT_ORIGIN).remove("resolved").apply()
                        htmlCache.clear()
                    }
                }
                sendJson(out, 200, obj("ok" to true, "bases" to JSONArray(bases()), "active" to origin(), "default" to DEFAULT_ORIGIN))
            }
            "/api/creds" -> {
                val u = (data["username"] ?: "").trim()
                val pw = data["password"]
                val auto = (data["auto"] ?: "") == "true" || data["auto"] == "1"
                if (u.isEmpty() && !auto) {
                    Creds.clear(ctx)
                } else {
                    Creds.save(ctx, u, pw, auto)
                }
                sendJson(out, 200, obj("ok" to true, "username" to Creds.user(ctx), "has_pass" to Creds.hasPass(ctx), "auto" to Creds.auto(ctx)))
            }
            "/api/autologin" -> {
                val r = autoLoginDetailed(8)
                if (r.ok) htmlCache.clear()
                sendJson(out, 200, obj("ok" to true, "logged_in" to r.ok, "log" to JSONArray(r.log)))
            }
            "/api/logout" -> {
                synchronized(lock) {
                    try { getHtml(origin() + "/profile/?action=logout") } catch (_: Exception) {}
                    prefs.edit().putString("username", "").apply()
                    htmlCache.clear()
                }
                sendJson(out, 200, obj("ok" to true))
            }
            else -> sendJson(out, 404, obj("error" to "not found"))
        }
    }

    private fun serveStatic(rawPath: String, out: OutputStream) {
        var path = if (rawPath == "/") "/index.html" else rawPath
        if (path.contains("..")) return sendJson(out, 403, obj("error" to "forbidden"))
        path = path.trimStart('/')
        val data = try {
            ctx.assets.open("web/$path").use { it.readBytes() }
        } catch (_: Exception) {
            return sendJson(out, 404, obj("error" to "not found"))
        }
        val ctype = when {
            path.endsWith(".html") -> "text/html; charset=utf-8"
            path.endsWith(".css") -> "text/css; charset=utf-8"
            path.endsWith(".js") -> "application/javascript; charset=utf-8"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".json") -> "application/json; charset=utf-8"
            else -> "application/octet-stream"
        }
        send(out, 200, data, ctype)
    }
}
