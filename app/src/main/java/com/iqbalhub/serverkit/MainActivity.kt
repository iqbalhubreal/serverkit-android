package com.iqbalhub.serverkit

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.FrameLayout
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.iqbalhub.serverkit.bridge.BridgeHost
import com.iqbalhub.serverkit.bridge.BrowserTabSpec
import com.iqbalhub.serverkit.bridge.ServerkitBridge

class MainActivity : AppCompatActivity(), BridgeHost {

    private lateinit var webView: WebView
    private lateinit var bridge: ServerkitBridge

    private var folderCallback: ((Uri?) -> Unit)? = null
    private var filesCallback: ((List<Uri>) -> Unit)? = null
    private var documentCallback: ((Uri?) -> Unit)? = null
    private var createCallback: ((Uri?) -> Unit)? = null

    private val folderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val cb = folderCallback
            folderCallback = null
            cb?.invoke(uri)
        }

    private val filesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val cb = filesCallback
            filesCallback = null
            cb?.invoke(uris ?: emptyList())
        }

    private val documentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val cb = documentCallback
            documentCallback = null
            cb?.invoke(uri)
        }

    private val createLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = createCallback
            createCallback = null
            cb?.invoke(if (result.resultCode == Activity.RESULT_OK) result.data?.data else null)
        }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional: servers run either way */ }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // In a debuggable build, chrome://inspect can inspect the UI and the in-app browser pages.
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        webView = WebView(this)
        // A WebView ignores its own padding, so the padding goes on a frame around it.
        val frame = FrameLayout(this).apply { addView(webView) }
        setContentView(frame)
        // Targeting Android 15 draws edge-to-edge; keep the web UI clear of the system bars,
        // cutouts and the on-screen keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        bridge = ServerkitBridge(applicationContext, this)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
            textZoom = 100
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            // The app UI is fully local: never navigate anywhere else.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != WebViewAssetLoader.DEFAULT_DOMAIN
        }
        webView.addJavascriptInterface(bridge, "ServerkitNative")
        // Back closes the editor or log screen first.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.__back ? window.__back() : false") { handled ->
                    if (handled != "true") moveTaskToBack(true)
                }
            }
        })
        webView.loadUrl("https://${WebViewAssetLoader.DEFAULT_DOMAIN}/assets/web/index.html")
    }

    override fun onResume() {
        super.onResume()
        // The Wi-Fi address may have changed while we were away.
        runJs("window.__nativeEvent && window.__nativeEvent('resume', {});")
    }

    override fun onDestroy() {
        // Servers keep running (they belong to the process and the foreground service);
        // only this screen detaches.
        bridge.destroy()
        webView.removeJavascriptInterface("ServerkitNative")
        webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ BridgeHost

    override fun runJs(js: String) {
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun pickFolder(callback: (Uri?) -> Unit) {
        runOnUiThread {
            folderCallback = callback
            folderLauncher.launch(null)
        }
    }

    override fun pickFiles(callback: (List<Uri>) -> Unit) {
        runOnUiThread {
            filesCallback = callback
            filesLauncher.launch(arrayOf("*/*"))
        }
    }

    override fun pickDocument(types: Array<String>, callback: (Uri?) -> Unit) {
        runOnUiThread {
            documentCallback = callback
            documentLauncher.launch(types)
        }
    }

    override fun createDocument(name: String, mime: String, callback: (Uri?) -> Unit) {
        runOnUiThread {
            createCallback = callback
            createLauncher.launch(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime).putExtra(Intent.EXTRA_TITLE, name)
            )
        }
    }

    override fun openBrowser(tabs: List<BrowserTabSpec>, selectId: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val existing = supportFragmentManager.findFragmentByTag(BrowserSheet.TAG) as? BrowserSheet
            if (existing != null && existing.isAdded) existing.reopen(tabs, selectId)
            else BrowserSheet.newInstance(tabs, selectId).show(supportFragmentManager, BrowserSheet.TAG)
        }
    }

    override fun launch(intent: Intent) {
        runOnUiThread { runCatching { startActivity(intent) } }
    }

    override fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        runOnUiThread {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onUiReady() { /* nothing to flush */ }
}
