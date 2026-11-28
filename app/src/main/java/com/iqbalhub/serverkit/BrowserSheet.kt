package com.iqbalhub.serverkit

import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.addCallback
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.iqbalhub.serverkit.bridge.BrowserTabSpec

/**
 * The in-app browser: a tall sheet that slides up from the bottom. Each running server gets a tab
 * at the top; every tab is its own WebView, so switching tabs keeps each page's state.
 */
class BrowserSheet : BottomSheetDialogFragment() {

    private class Tab(val id: String, var title: String, var url: String) {
        lateinit var web: WebView
        lateinit var holder: LinearLayout
        lateinit var label: TextView
    }

    private val tabs = ArrayList<Tab>()
    private var current: Tab? = null

    private lateinit var tabStrip: LinearLayout
    private lateinit var webHost: FrameLayout
    private lateinit var address: TextView
    private lateinit var progress: ProgressBar

    private var accent = Color.parseColor("#0F766E")
    private var onSurface = Color.BLACK

    // ------------------------------------------------------------------ lifecycle

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val d = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        d.behavior.skipCollapsed = true
        d.behavior.isDraggable = false          // dragging would fight with scrolling inside the page
        d.onBackPressedDispatcher.addCallback(this) {
            val web = current?.web
            if (web != null && web.canGoBack()) web.goBack() else dismiss()
        }
        return d
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        accent = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, accent)
        onSurface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.92f).toInt()
            )
        }

        // grab handle (visual only)
        root.addView(View(ctx).apply {
            background = GradientDrawable().apply { cornerRadius = dp(2f); setColor(withAlpha(onSurface, 70)) }
        }, LinearLayout.LayoutParams(dp(36f).toInt(), dp(4f).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8f).toInt(); bottomMargin = dp(6f).toInt()
        })

        // tab strip
        tabStrip = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0) }
        root.addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(tabStrip) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // toolbar: back, reload, address, open in Chrome, close
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt(), dp(4f).toInt())
        }
        bar.addView(toolButton("‹", "Back") { current?.web?.takeIf { it.canGoBack() }?.goBack() })
        bar.addView(toolButton("↻", "Reload") { current?.web?.reload() })
        address = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(onSurface)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
            background = GradientDrawable().apply { cornerRadius = dp(10f); setColor(withAlpha(onSurface, 24)) }
        }
        bar.addView(address, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4f).toInt(); marginEnd = dp(4f).toInt()
        })
        bar.addView(toolButton("↗", "Open in Chrome") { openExternal(current?.url) })
        bar.addView(toolButton("✕", "Close browser") { dismiss() })
        root.addView(bar)

        progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.INVISIBLE }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3f).toInt()))

        webHost = FrameLayout(ctx)
        root.addView(webHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // build tabs from the arguments
        val ids = arguments?.getStringArray(ARG_IDS) ?: emptyArray()
        val titles = arguments?.getStringArray(ARG_TITLES) ?: emptyArray()
        val urls = arguments?.getStringArray(ARG_URLS) ?: emptyArray()
        val select = arguments?.getString(ARG_SELECT)
        ids.indices.forEach { addTab(BrowserTabSpec(ids[it], titles[it], urls[it])) }
        select(tabs.firstOrNull { it.id == select } ?: tabs.firstOrNull())
        return root
    }

    override fun onDestroyView() {
        tabs.forEach { t ->
            (t.web.parent as? ViewGroup)?.removeView(t.web)
            t.web.stopLoading()
            t.web.destroy()
        }
        tabs.clear()
        current = null
        super.onDestroyView()
    }

    // ------------------------------------------------------------------ tabs

    /** Called when another "open" arrives while the sheet is already showing. */
    fun sync(specs: List<BrowserTabSpec>, selectId: String) {
        if (view == null) return
        specs.forEach { spec ->
            if (tabs.none { it.id == spec.id }) addTab(spec)
        }
        select(tabs.firstOrNull { it.id == selectId } ?: current)
    }

    private fun addTab(spec: BrowserTabSpec) {
        val ctx = requireContext()
        val tab = Tab(spec.id, spec.title, spec.url)
        tab.web = makeWeb(tab)

        tab.label = TextView(ctx).apply {
            text = spec.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(170f).toInt()
            setPadding(dp(14f).toInt(), dp(8f).toInt(), dp(6f).toInt(), dp(8f).toInt())
            setOnClickListener { select(tab) }
        }
        val close = TextView(ctx).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            contentDescription = "Close tab ${spec.title}"
            setPadding(dp(6f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
            setOnClickListener { closeTab(tab) }
        }
        tab.holder = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tab.label)
            addView(close)
        }
        tabStrip.addView(tab.holder, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6f).toInt() })
        tabs.add(tab)
        webHost.addView(tab.web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        tab.web.visibility = View.GONE
        tab.web.loadUrl(spec.url)
    }

    private fun select(tab: Tab?) {
        if (tab == null) return
        current = tab
        tabs.forEach { t ->
            val selected = t === tab
            t.web.visibility = if (selected) View.VISIBLE else View.GONE
            t.holder.background = GradientDrawable().apply {
                cornerRadius = dp(18f)
                if (selected) setColor(accent) else setColor(withAlpha(onSurface, 28))
            }
            val fg = if (selected) Color.WHITE else onSurface
            t.label.setTextColor(fg)
            (t.holder.getChildAt(1) as TextView).setTextColor(fg)
        }
        updateChrome()
    }

    private fun closeTab(tab: Tab) {
        val index = tabs.indexOf(tab)
        tabs.remove(tab)
        tabStrip.removeView(tab.holder)
        webHost.removeView(tab.web)
        tab.web.stopLoading()
        tab.web.destroy()
        if (tabs.isEmpty()) { dismiss(); return }
        if (current === tab) select(tabs[minOf(index, tabs.size - 1)])
    }

    private fun updateChrome() {
        address.text = current?.url ?: ""
    }

    // ------------------------------------------------------------------ web views

    private fun makeWeb(tab: Tab): WebView = WebView(requireContext()).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        setDownloadListener { url, _, _, _, _ -> openExternal(url) }

        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (url != null && !url.startsWith("data:")) tab.url = url
                if (tab === current) updateChrome()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url != null && !url.startsWith("data:")) tab.url = url
                if (tab === current) updateChrome()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return true
                if (scheme == "http" || scheme == "https") return false
                if (request.isForMainFrame) openExternal(request.url.toString())   // mailto:, tel:, intent: ...
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                val failing = request.url.toString()
                view.loadDataWithBaseURL(failing, errorPage(failing, error.description?.toString() ?: "Error"), "text/html", "utf-8", failing)
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (tab !== current) return
                this@BrowserSheet.progress.progress = newProgress
                this@BrowserSheet.progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.INVISIBLE
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank() && !title.startsWith("data:")) { /* keep the server name as the tab label */ }
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(requireContext()).setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(requireContext()).setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }
        }
    }

    private fun errorPage(url: String, reason: String): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        return "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>:root{color-scheme:light dark}body{font:16px system-ui,sans-serif;padding:28px;line-height:1.5}" +
            "h1{font-size:20px}code{word-break:break-all}a{display:inline-block;margin-top:14px;padding:10px 18px;" +
            "border-radius:10px;background:#0F766E;color:#fff;text-decoration:none;font-weight:600}</style></head><body>" +
            "<h1>Can't reach this page</h1><p><code>${esc(url)}</code></p><p>${esc(reason)}</p>" +
            "<p>Is the server still running? Check it in the Servers screen.</p><a href=\"${esc(url)}\">Try again</a></body></html>"
    }

    // ------------------------------------------------------------------ small helpers

    private fun openExternal(url: String?) {
        if (url.isNullOrBlank()) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun toolButton(glyph: String, description: String, onClick: () -> Unit): TextView = TextView(requireContext()).apply {
        text = glyph
        contentDescription = description
        gravity = Gravity.CENTER
        setTextColor(onSurface)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        minWidth = dp(40f).toInt()
        minHeight = dp(40f).toInt()
        setOnClickListener { onClick() }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun withAlpha(color: Int, alpha: Int): Int = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    companion object {
        private const val ARG_IDS = "ids"
        private const val ARG_TITLES = "titles"
        private const val ARG_URLS = "urls"
        private const val ARG_SELECT = "select"
        const val TAG = "browser"

        fun newInstance(specs: List<BrowserTabSpec>, selectId: String) = BrowserSheet().apply {
            arguments = Bundle().apply {
                putStringArray(ARG_IDS, specs.map { it.id }.toTypedArray())
                putStringArray(ARG_TITLES, specs.map { it.title }.toTypedArray())
                putStringArray(ARG_URLS, specs.map { it.url }.toTypedArray())
                putString(ARG_SELECT, selectId)
            }
        }
    }
}
