package com.film2media.tv

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import androidx.activity.result.contract.ActivityResultContracts
import org.json.JSONObject
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var fullscreen: FrameLayout
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var server: LocalServer? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
        fileCb?.onReceiveValue(uris)
        fileCb = null
    }

    inner class Bridge {
        @JavascriptInterface
        fun download(url: String, name: String) {
            val n = name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
            val kept = Dl.add(this@MainActivity, n, n, false, listOf(Spec(url, n)))
            val msg = if (kept > 0) "Continuing where it stopped (%.0f MB kept)".format(kept / 1048576.0) else "Added to Downloads"
            runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        }

        @JavascriptInterface
        fun exportAdm(url: String, name: String) {
            runOnUiThread {
                val sent = listOf("com.dv.adm.pay", "com.dv.adm").any { pkg ->
                    listOf(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), "video/*"),
                        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)).any { i ->
                        try {
                            startActivity(i.setPackage(pkg).putExtra(Intent.EXTRA_TITLE, name).putExtra("title", name)); true
                        } catch (e: Exception) { false }
                    }
                }
                if (!sent) Toast.makeText(this@MainActivity, "ADM is not installed", Toast.LENGTH_LONG).show()
            }
        }

        @JavascriptInterface
        fun openExternal(url: String, title: String) {
            runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_VIEW)
                    i.setDataAndType(Uri.parse(url), "video/*")
                    i.putExtra("title", title)
                    startActivity(Intent.createChooser(i, "Play with"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "No player app found", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun downloadZip(json: String) {
            val j = JSONObject(json)
            val a = j.getJSONArray("files")
            val files = (0 until a.length()).map { Spec(a.getJSONObject(it).getString("url"), a.getJSONObject(it).getString("name")) }
            val name = j.getString("name").replace(Regex("[^A-Za-z0-9._ -]"), "_") + ".zip"
            if (files.isNotEmpty()) {
                val kept = Dl.add(this@MainActivity, j.getString("title"), name, true, files)
                if (kept > 0) runOnUiThread { Toast.makeText(this@MainActivity, "Continuing where it stopped (%.0f MB kept)".format(kept / 1048576.0), Toast.LENGTH_SHORT).show() }
            }
        }

        @JavascriptInterface fun downloadsJson(): String = Dl.json(this@MainActivity)
        @JavascriptInterface fun pauseDownload(id: String) = Dl.pause(this@MainActivity, id)
        @JavascriptInterface fun resumeDownload(id: String) = Dl.resume(this@MainActivity, id)
        @JavascriptInterface fun removeDownload(id: String) = Dl.remove(this@MainActivity, id)
        @JavascriptInterface fun cacheJson(): String = Dl.cacheJson(this@MainActivity)
        @JavascriptInterface fun resumeAll() = Dl.resumeAll(this@MainActivity)
        @JavascriptInterface fun clearFinished() = Dl.clearFinished(this@MainActivity)
        @JavascriptInterface fun clearCache() = Dl.clearCache(this@MainActivity)
        @JavascriptInterface fun dlSetting(k: String, d: Int): Int = Dl.prefs(this@MainActivity).getInt(k, d)
        @JavascriptInterface fun setDlSetting(k: String, v: Int) { Dl.prefs(this@MainActivity).edit().putInt(k, v).apply() }

        @JavascriptInterface
        fun setPlayerMode(on: Boolean) {
            runOnUiThread { applyPlayerMode(on) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        webView = findViewById(R.id.webview)
        fullscreen = findViewById(R.id.fullscreen)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
        }

        // Built-in server (no Termux / Python needed)
        val srv = LocalServer(applicationContext)
        srv.start()
        server = srv

        // continue anything interrupted by a crash, swipe-away or reboot
        Dl.onAppOpen(applicationContext)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.allowFileAccess = false
        ws.allowContentAccess = false
        ws.textZoom = 100
        ws.userAgentString = ws.userAgentString + " Film2Media/1.0"
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.setBackgroundColor(0xFF0B0B0E.toInt())

        CookieManager.getInstance().setAcceptCookie(true)
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                return handleUri(uri)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customCb = callback
                fullscreen.addView(
                    view,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                fullscreen.visibility = View.VISIBLE
                webView.visibility = View.INVISIBLE
            }

            override fun onHideCustomView() {
                hideCustom()
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = filePathCallback
                return try {
                    picker.launch(fileChooserParams!!.createIntent())
                    true
                } catch (e: Exception) {
                    fileCb = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    hideCustom()
                    return
                }
                webView.evaluateJavascript("(window.__back&&window.__back())?'1':'0'") { r ->
                    if (r != "\"1\"") finish()
                }
            }
        })

        webView.loadUrl("http://127.0.0.1:${srv.port}/")
    }

    private fun applyPlayerMode(on: Boolean) {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        if (on) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            WindowCompat.setDecorFitsSystemWindows(window, false)
            if (Build.VERSION.SDK_INT >= 28) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            c.show(WindowInsetsCompat.Type.systemBars())
            WindowCompat.setDecorFitsSystemWindows(window, true)
        }
    }

    private fun handleUri(uri: Uri): Boolean {
        val scheme = uri.scheme ?: return true
        if (scheme == "http" || scheme == "https") {
            // only the bundled UI may load inside the WebView
            return uri.host != "127.0.0.1"
        }
        return true
    }

    private fun hideCustom() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        customView = null
        customCb?.onCustomViewHidden()
        customCb = null
        webView.visibility = View.VISIBLE
        webView.requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val js = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "if(v.paused)v.play();else v.pause();"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "v.play();"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "v.pause();"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "v.currentTime+=15;"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "v.currentTime-=15;"
            else -> null
        }
        if (js != null) {
            webView.evaluateJavascript("(function(){var v=document.querySelector('video');if(!v)return;$js})()", null)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        webView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v&&!v.paused)v.pause()})()", null)
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        server?.stop()
        webView.destroy()
        super.onDestroy()
    }
}
