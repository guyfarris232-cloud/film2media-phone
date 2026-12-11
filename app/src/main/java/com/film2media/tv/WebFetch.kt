package com.film2media.tv

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Last resort: load the page in a hidden browser (the same engine Chrome uses). */
object WebFetch {
    private val ui = Handler(Looper.getMainLooper())

    fun looksReal(h: String): Boolean = h.length > 2000 &&
        listOf(".mkv", "og:image", "<article", "id=\"authform\"", "action=logout").any { h.contains(it) }

    /** Call from a background thread only. Tries with the app's login, then as a fresh visitor. */
    @Synchronized
    fun get(ctx: Context, url: String): Pair<String, String>? =
        load(ctx, url, true) ?: load(ctx, url, false)

    @SuppressLint("SetJavaScriptEnabled")
    private fun load(ctx: Context, url: String, login: Boolean): Pair<String, String>? {
        val latch = CountDownLatch(1)
        var result: Pair<String, String>? = null
        var view: WebView? = null
        var over = false
        ui.post {
            try {
                val jar = CookieManager.getInstance()
                jar.removeAllCookies(null)
                if (login) {
                    val store = (java.net.CookieHandler.getDefault() as? java.net.CookieManager)?.cookieStore
                    store?.get(URI(url))?.forEach { jar.setCookie(url, "${it.name}=${it.value}; path=/") }
                }
                val w = WebView(ctx)
                view = w
                w.settings.javaScriptEnabled = true
                w.settings.domStorageEnabled = true
                w.settings.blockNetworkImage = true
                w.settings.userAgentString = WebSettings.getDefaultUserAgent(ctx).replace("; wv", "").replace("Version/4.0 ", "")
                w.webViewClient = WebViewClient()
                w.loadUrl(url)
                // poll: slow pages and "checking your browser" screens need time
                var left = 30
                val poll = object : Runnable {
                    override fun run() {
                        if (over) return
                        val self = this
                        w.evaluateJavascript("document.readyState=='loading'?'':document.documentElement.outerHTML") { r ->
                            val html = try { JSONTokener(r).nextValue() as? String } catch (e: Exception) { null }
                            if (html != null && looksReal(html)) {
                                result = Pair(html, w.url ?: url)
                                latch.countDown()
                            } else if (--left > 0) ui.postDelayed(self, 1000) else latch.countDown()
                        }
                    }
                }
                ui.postDelayed(poll, 1000)
            } catch (e: Exception) {
                latch.countDown()
            }
        }
        latch.await(35, TimeUnit.SECONDS)
        ui.post { over = true; view?.destroy() }
        return result
    }
}
