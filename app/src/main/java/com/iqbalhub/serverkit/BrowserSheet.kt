package com.iqbalhub.serverkit

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.Base64
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.iqbalhub.serverkit.bridge.BrowserTabSpec
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The in-app browser: a tall (97%) rounded sheet that slides up from the bottom.
 * Each running server gets its own tab and WebView. Closing the sheet only hides it, so page state
 * and console messages are still there when it is opened again.
 *
 * Features:
 * - Rounded pill tab strip with live status dot and pinned close button
 * - Editable address bar (supports relative paths like /api/hello and full URLs)
 * - Back, Forward, Reload/Stop, Copy URL, Desktop/Mobile viewport toggle, Open externally
 * - Collapsible per-tab JS Console drawer with level filtering and error badge
 */
class BrowserSheet : BottomSheetDialogFragment() {

    private enum class ConsoleFilter { ALL, ERRORS, WARN }

    private class ConsoleEntry(
        val level: ConsoleMessage.MessageLevel,
        val message: String,
        val source: String,
        val line: Int,
        val time: String
    )

    private class Tab(val id: String, var title: String, var url: String, var baseOrigin: String) {
        lateinit var web: WebView
        lateinit var holder: LinearLayout
        lateinit var dot: View
        lateinit var label: TextView
        lateinit var closeBtn: TextView
        var defaultUserAgent: String = ""
        var desktopMode: Boolean = false
        var isLoading: Boolean = false
        var hasError: Boolean = false
        val logs = ArrayList<ConsoleEntry>()
        var errorCount: Int = 0
        var warnCount: Int = 0
    }

    private val tabs = ArrayList<Tab>()
    private var current: Tab? = null

    private lateinit var tabStrip: LinearLayout
    private lateinit var webHost: FrameLayout
    private lateinit var addressInput: EditText
    private lateinit var backBtn: TextView
    private lateinit var forwardBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var copyBtn: TextView
    private lateinit var desktopBtn: TextView
    private lateinit var consoleBtn: TextView
    private lateinit var progress: ProgressBar

    private lateinit var consoleDrawer: LinearLayout
    private lateinit var consoleList: LinearLayout
    private lateinit var consoleScroll: ScrollView
    private lateinit var consoleSummary: TextView
    private val filterChips = HashMap<ConsoleFilter, TextView>()
    private var consoleFilter: ConsoleFilter = ConsoleFilter.ALL
    private var consoleOpen: Boolean = false

    private var accent = Color.parseColor("#0F766E")
    private var surface = Color.WHITE
    private var surfaceContainer = Color.parseColor("#F1F5F9")
    private var onSurface = Color.parseColor("#0F172A")
    private var onSurfaceMuted = Color.parseColor("#64748B")
    private var errorColor = Color.parseColor("#DC2626")
    private var warnColor = Color.parseColor("#D97706")
    private var okColor = Color.parseColor("#16A34A")

    private val copyResetRunnable = Runnable {
        if (view != null) copyBtn.text = "Copy"
    }

    private var hiddenByUser = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingDownload: String? = null
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val clip = data?.clipData
        val uris: Array<Uri>? = when {
            result.resultCode != Activity.RESULT_OK -> null
            clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
            else -> data?.data?.let { arrayOf(it) }
        }
        fileCallback?.onReceiveValue(uris)
        fileCallback = null
    }

    private val saveDownload = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val url = pendingDownload
        pendingDownload = null
        val target = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && url != null && target != null) download(url, target)
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hiddenByUser = savedInstanceState?.getBoolean(STATE_HIDDEN) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_HIDDEN, hiddenByUser)
    }

    override fun onStart() {
        super.onStart()
        if (hiddenByUser) dialog?.hide()      // DialogFragment shows itself again on every start
    }

    private fun hideSheet() {
        exitFullscreen()
        hiddenByUser = true
        tabs.forEach { it.web.onPause() }        // no timers or animations while out of sight
        dialog?.hide()
    }

    fun reopen(specs: List<BrowserTabSpec>, selectId: String) {
        sync(specs, selectId)
        hiddenByUser = false
        tabs.forEach { it.web.onResume() }
        dialog?.show()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val d = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        d.behavior.skipCollapsed = true
        d.behavior.isDraggable = false          // dragging would fight with scrolling inside the page
        d.setCanceledOnTouchOutside(false)
        d.behavior.peekHeight = (resources.displayMetrics.heightPixels * SHEET_HEIGHT_FRACTION).toInt()
        d.setOnShowListener {
            val sheet = d.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.setBackgroundColor(Color.TRANSPARENT)
            sheet?.layoutParams?.height = (resources.displayMetrics.heightPixels * SHEET_HEIGHT_FRACTION).toInt()
            sheet?.requestLayout()
        }
        d.onBackPressedDispatcher.addCallback(this) {
            if (fullscreenView != null) {
                exitFullscreen()
                return@addCallback
            }
            if (consoleOpen) {
                setConsoleOpen(false)
                return@addCallback
            }
            val web = current?.web
            if (web != null && web.canGoBack()) web.goBack() else hideSheet()
        }
        return d
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        resolveColors(ctx)

        val sheetHeight = (resources.displayMetrics.heightPixels * SHEET_HEIGHT_FRACTION).toInt()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, sheetHeight)
            background = GradientDrawable().apply {
                setColor(surface)
                val r = dp(20f)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            clipToOutline = true
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(0, 0, 0, bottom)
            insets
        }

        // Grab handle
        root.addView(View(ctx).apply {
            background = GradientDrawable().apply { cornerRadius = dp(2f); setColor(withAlpha(onSurface, 55)) }
        }, LinearLayout.LayoutParams(dp(40f).toInt(), dp(4f).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8f).toInt()
            bottomMargin = dp(4f).toInt()
        })

        // Top row: scrollable pill tab strip + pinned close button
        val tabRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f).toInt(), dp(2f).toInt(), dp(6f).toInt(), dp(4f).toInt())
        }
        tabStrip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tabScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabStrip)
        }
        tabRow.addView(tabScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabRow.addView(
            navButton("✕", "Close browser") { hideSheet() },
            LinearLayout.LayoutParams(dp(48f).toInt(), dp(48f).toInt()).apply { marginStart = dp(4f).toInt() }
        )
        root.addView(tabRow)

        // Navigation + editable URL bar
        val addrRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f).toInt(), dp(2f).toInt(), dp(6f).toInt(), dp(4f).toInt())
        }
        backBtn = navButton("‹", "Back") { current?.web?.takeIf { it.canGoBack() }?.goBack() }
        forwardBtn = navButton("›", "Forward") { current?.web?.takeIf { it.canGoForward() }?.goForward() }
        reloadBtn = navButton("↻", "Reload or stop") {
            val tab = current ?: return@navButton
            if (tab.isLoading) tab.web.stopLoading() else tab.web.reload()
        }

        addressInput = EditText(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(onSurface)
            setHintTextColor(onSurfaceMuted)
            hint = "Enter URL or /path"
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            background = GradientDrawable().apply {
                cornerRadius = dp(12f)
                setColor(surfaceContainer)
                setStroke(dp(1f).toInt(), withAlpha(onSurface, 22))
            }
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(12f).toInt(), dp(8f).toInt())
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    navigateToInput()
                    true
                } else false
            }
        }

        addrRow.addView(backBtn, LinearLayout.LayoutParams(dp(44f).toInt(), dp(48f).toInt()))
        addrRow.addView(forwardBtn, LinearLayout.LayoutParams(dp(44f).toInt(), dp(48f).toInt()))
        addrRow.addView(addressInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4f).toInt()
            marginEnd = dp(4f).toInt()
        })
        addrRow.addView(reloadBtn, LinearLayout.LayoutParams(dp(44f).toInt(), dp(48f).toInt()))
        root.addView(addrRow)

        // Slim action chip strip: Copy | Desktop | Console | External
        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f).toInt(), dp(2f).toInt(), dp(10f).toInt(), dp(6f).toInt())
        }
        copyBtn = actionChip("Copy") { copyCurrentUrl() }
        desktopBtn = actionChip("Desktop") { toggleDesktopMode() }
        consoleBtn = actionChip("Console") { setConsoleOpen(!consoleOpen) }
        val extBtn = actionChip("Open ↗") { openExternal(current?.url) }

        actionRow.addView(copyBtn, chipParams())
        actionRow.addView(desktopBtn, chipParams())
        actionRow.addView(consoleBtn, chipParams())
        actionRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        actionRow.addView(extBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(actionRow)

        // Progress bar / subtle divider
        progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.INVISIBLE
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2.5f).toInt()))
        root.addView(View(ctx).apply { setBackgroundColor(withAlpha(onSurface, 20)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f).toInt().coerceAtLeast(1)))

        // WebView area
        webHost = FrameLayout(ctx)
        root.addView(webHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Collapsible JS console drawer
        consoleDrawer = buildConsoleDrawer(ctx)
        consoleDrawer.visibility = View.GONE
        root.addView(consoleDrawer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (sheetHeight * 0.30f).toInt()))

        // Build initial tabs
        val ids = arguments?.getStringArray(ARG_IDS) ?: emptyArray()
        val titles = arguments?.getStringArray(ARG_TITLES) ?: emptyArray()
        val urls = arguments?.getStringArray(ARG_URLS) ?: emptyArray()
        val select = arguments?.getString(ARG_SELECT)
        ids.indices.forEach { addTab(BrowserTabSpec(ids[it], titles[it], urls[it])) }
        select(tabs.firstOrNull { it.id == select } ?: tabs.firstOrNull())
        return root
    }

    override fun onDestroyView() {
        exitFullscreen()
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        copyBtn.removeCallbacks(copyResetRunnable)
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

    /** Brings the tabs up to date: servers may have been stopped, started or moved to another port. */
    fun sync(specs: List<BrowserTabSpec>, selectId: String) {
        if (view == null) return
        tabs.filter { t -> specs.none { it.id == t.id } }.forEach { removeTab(it) }
        specs.forEach { spec ->
            val tab = tabs.firstOrNull { it.id == spec.id }
            if (tab == null) {
                addTab(spec)
            } else {
                tab.title = spec.title
                tab.label.text = spec.title
                val origin = extractOrigin(spec.url)
                if (origin != tab.baseOrigin) {
                    tab.baseOrigin = origin
                    tab.url = spec.url
                    tab.web.loadUrl(spec.url)
                }
            }
        }
        select(tabs.firstOrNull { it.id == selectId } ?: tabs.firstOrNull())
    }

    private fun removeTab(tab: Tab) {
        tabs.remove(tab)
        tabStrip.removeView(tab.holder)
        webHost.removeView(tab.web)
        tab.web.stopLoading()
        tab.web.destroy()
        if (current === tab) current = null
    }

    private fun addTab(spec: BrowserTabSpec) {
        val ctx = requireContext()
        val origin = extractOrigin(spec.url)
        val tab = Tab(spec.id, spec.title, spec.url, origin)
        tab.web = makeWeb(tab)

        tab.dot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(okColor)
            }
        }
        tab.label = TextView(ctx).apply {
            text = spec.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(165f).toInt()
            setPadding(dp(7f).toInt(), dp(12f).toInt(), dp(4f).toInt(), dp(12f).toInt())
            setOnClickListener { select(tab) }
        }
        tab.closeBtn = TextView(ctx).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            contentDescription = "Close tab ${spec.title}"
            gravity = Gravity.CENTER
            minWidth = dp(40f).toInt()
            minHeight = dp(44f).toInt()
            setOnClickListener { closeTab(tab) }
        }
        tab.holder = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11f).toInt(), 0, 0, 0)
            addView(tab.dot, LinearLayout.LayoutParams(dp(7f).toInt(), dp(7f).toInt()))
            addView(tab.label)
            addView(tab.closeBtn)
            setOnClickListener { select(tab) }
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
                if (selected) {
                    setColor(accent)
                } else {
                    setColor(surfaceContainer)
                    setStroke(dp(1f).toInt(), withAlpha(onSurface, 20))
                }
            }
            val fg = if (selected) Color.WHITE else onSurface
            t.label.setTextColor(fg)
            t.label.typeface = Typeface.create(Typeface.DEFAULT, if (selected) Typeface.BOLD else Typeface.NORMAL)
            t.closeBtn.setTextColor(withAlpha(fg, if (selected) 220 else 150))
            updateTabDot(t, selected)
        }
        val loaded = tab.web.progress
        progress.progress = loaded
        progress.visibility = if (tab.isLoading && loaded < 100) View.VISIBLE else View.INVISIBLE
        updateChrome()
        if (consoleOpen) renderConsole()
    }

    private fun updateTabDot(t: Tab, selected: Boolean = t === current) {
        val color = when {
            t.hasError -> if (selected) Color.parseColor("#FCA5A5") else errorColor
            t.isLoading -> if (selected) Color.parseColor("#FDE68A") else warnColor
            else -> if (selected) Color.parseColor("#86EFAC") else okColor
        }
        t.dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun closeTab(tab: Tab) {
        val index = tabs.indexOf(tab)
        val wasCurrent = current === tab
        removeTab(tab)
        if (tabs.isEmpty()) { dismiss(); return }
        if (wasCurrent) select(tabs[minOf(index, tabs.size - 1)])
    }

    private fun updateChrome() {
        val tab = current ?: return
        if (!addressInput.hasFocus()) {
            addressInput.setText(tab.url)
        }
        val canBack = tab.web.canGoBack()
        val canForward = tab.web.canGoForward()
        backBtn.isEnabled = canBack
        backBtn.alpha = if (canBack) 1f else 0.3f
        forwardBtn.isEnabled = canForward
        forwardBtn.alpha = if (canForward) 1f else 0.3f
        reloadBtn.text = if (tab.isLoading) "✕" else "↻"
        reloadBtn.contentDescription = if (tab.isLoading) "Stop loading" else "Reload"

        styleToggleChip(desktopBtn, tab.desktopMode, if (tab.desktopMode) "Desktop ✓" else "Desktop")

        val consoleLabel = when {
            tab.errorCount > 0 -> "Console (${tab.errorCount})"
            tab.logs.isNotEmpty() -> "Console (${tab.logs.size})"
            else -> "Console"
        }
        styleToggleChip(consoleBtn, consoleOpen, consoleLabel, hasErrors = tab.errorCount > 0)
    }

    // ------------------------------------------------------------------ actions

    private fun navigateToInput() {
        val tab = current ?: return
        val raw = addressInput.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        val target = when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            raw.startsWith("/") -> "${tab.baseOrigin}$raw"
            raw.startsWith("localhost", ignoreCase = true) || raw.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+.*")) -> "http://$raw"
            else -> "${tab.baseOrigin}/$raw"
        }
        addressInput.clearFocus()
        hideKeyboard(addressInput)
        tab.url = target
        tab.web.loadUrl(target)
        updateChrome()
    }

    private fun copyCurrentUrl() {
        val url = current?.url ?: return
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Serverkit URL", url))
        copyBtn.removeCallbacks(copyResetRunnable)
        copyBtn.text = "Copied ✓"
        copyBtn.postDelayed(copyResetRunnable, 1500L)
    }

    private fun toggleDesktopMode() {
        val tab = current ?: return
        tab.desktopMode = !tab.desktopMode
        tab.web.settings.apply {
            userAgentString = if (tab.desktopMode) DESKTOP_UA else tab.defaultUserAgent
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        tab.web.reload()
        updateChrome()
    }

    private fun setConsoleOpen(open: Boolean) {
        consoleOpen = open
        consoleDrawer.visibility = if (open) View.VISIBLE else View.GONE
        updateChrome()
        if (open) renderConsole()
    }

    // ------------------------------------------------------------------ console drawer

    private fun buildConsoleDrawer(ctx: Context): LinearLayout {
        val drawer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceContainer)
        }

        // Top border
        drawer.addView(View(ctx).apply { setBackgroundColor(withAlpha(onSurface, 35)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f).toInt().coerceAtLeast(1)))

        // Header bar
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f).toInt(), dp(6f).toInt(), dp(8f).toInt(), dp(6f).toInt())
        }
        val title = TextView(ctx).apply {
            text = "Console"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(onSurface)
        }
        consoleSummary = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(onSurfaceMuted)
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
        }
        header.addView(title)
        header.addView(consoleSummary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        listOf(
            ConsoleFilter.ALL to "All",
            ConsoleFilter.ERRORS to "Errors",
            ConsoleFilter.WARN to "Warn"
        ).forEach { (filter, label) ->
            val chip = TextView(ctx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                minHeight = dp(40f).toInt()
                setPadding(dp(10f).toInt(), 0, dp(10f).toInt(), 0)
                setOnClickListener {
                    consoleFilter = filter
                    renderConsole()
                }
            }
            filterChips[filter] = chip
            header.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4f).toInt()
            })
        }

        val clearBtn = TextView(ctx).apply {
            text = "Clear"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(accent)
            gravity = Gravity.CENTER
            minHeight = dp(40f).toInt()
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
            setOnClickListener {
                current?.let {
                    it.logs.clear()
                    it.errorCount = 0
                    it.warnCount = 0
                }
                updateChrome()
                renderConsole()
            }
        }
        val closeDrawer = TextView(ctx).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(onSurfaceMuted)
            contentDescription = "Hide console"
            gravity = Gravity.CENTER
            minWidth = dp(40f).toInt()
            minHeight = dp(40f).toInt()
            setOnClickListener { setConsoleOpen(false) }
        }
        header.addView(clearBtn)
        header.addView(closeDrawer)
        drawer.addView(header)

        // Divider under header
        drawer.addView(View(ctx).apply { setBackgroundColor(withAlpha(onSurface, 20)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f).toInt().coerceAtLeast(1)))

        // Log list
        consoleList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(10f).toInt())
        }
        consoleScroll = ScrollView(ctx).apply { addView(consoleList) }
        drawer.addView(consoleScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return drawer
    }

    private fun renderConsole() {
        val ctx = context ?: return
        val tab = current
        filterChips.forEach { (filter, chip) ->
            val active = filter == consoleFilter
            chip.background = GradientDrawable().apply {
                cornerRadius = dp(10f)
                setColor(if (active) accent else withAlpha(onSurface, 18))
            }
            chip.setTextColor(if (active) Color.WHITE else onSurface)
        }

        consoleList.removeAllViews()
        if (tab == null) {
            consoleSummary.text = ""
            return
        }
        consoleSummary.text = "${tab.errorCount} err · ${tab.warnCount} warn"

        val entries = tab.logs.filter { e ->
            when (consoleFilter) {
                ConsoleFilter.ALL -> true
                ConsoleFilter.ERRORS -> e.level == ConsoleMessage.MessageLevel.ERROR
                ConsoleFilter.WARN -> e.level == ConsoleMessage.MessageLevel.WARNING
            }
        }
        if (entries.isEmpty()) {
            consoleList.addView(TextView(ctx).apply {
                text = if (tab.logs.isEmpty()) "No console messages yet." else "No messages match this filter."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(onSurfaceMuted)
                setPadding(dp(4f).toInt(), dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt())
            })
            return
        }

        entries.forEach { e ->
            val (badge, color) = when (e.level) {
                ConsoleMessage.MessageLevel.ERROR -> "ERR" to errorColor
                ConsoleMessage.MessageLevel.WARNING -> "WRN" to warnColor
                ConsoleMessage.MessageLevel.DEBUG -> "DBG" to onSurfaceMuted
                else -> "LOG" to onSurface
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4f).toInt(), dp(5f).toInt(), dp(4f).toInt(), dp(5f).toInt())
            }
            val msgView = TextView(ctx).apply {
                text = "[$badge] ${e.message}"
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(color)
                setTextIsSelectable(true)
            }
            val srcShort = e.source.substringAfterLast('/').ifBlank { e.source }
            val metaView = TextView(ctx).apply {
                text = if (srcShort.isNotEmpty() && e.line > 0) "${e.time} · $srcShort:${e.line}" else e.time
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(onSurfaceMuted)
            }
            row.addView(msgView)
            row.addView(metaView)
            consoleList.addView(row)
            consoleList.addView(View(ctx).apply { setBackgroundColor(withAlpha(onSurface, 16)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        }
        consoleScroll.post { consoleScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun recordConsole(tab: Tab, msg: ConsoleMessage) {
        if (tab.logs.size >= MAX_CONSOLE_ENTRIES) {
            val dropped = tab.logs.removeAt(0)
            if (dropped.level == ConsoleMessage.MessageLevel.ERROR) tab.errorCount = (tab.errorCount - 1).coerceAtLeast(0)
            if (dropped.level == ConsoleMessage.MessageLevel.WARNING) tab.warnCount = (tab.warnCount - 1).coerceAtLeast(0)
        }
        val level = msg.messageLevel()
        if (level == ConsoleMessage.MessageLevel.ERROR) tab.errorCount++
        if (level == ConsoleMessage.MessageLevel.WARNING) tab.warnCount++
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        tab.logs.add(ConsoleEntry(level, msg.message().orEmpty(), msg.sourceId().orEmpty(), msg.lineNumber(), time))
        if (tab === current) {
            updateChrome()
            if (consoleOpen) renderConsole()
        }
    }

    // ------------------------------------------------------------------ web views

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWeb(tab: Tab): WebView = WebView(requireContext()).apply {
        tab.defaultUserAgent = settings.userAgentString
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
        setDownloadListener { url, _, disposition, mime, _ -> startDownload(url, disposition, mime) }

        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                tab.isLoading = true
                tab.hasError = false
                if (url != null && !url.startsWith("data:")) tab.url = url
                updateTabDot(tab)
                if (tab === current) updateChrome()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                tab.isLoading = false
                if (url != null && !url.startsWith("data:")) tab.url = url
                if (tab.desktopMode) view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
                updateTabDot(tab)
                if (tab === current) updateChrome()
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return true
                if (scheme == "http" || scheme == "https") return false
                if (request.isForMainFrame) openExternal(request.url.toString())
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                tab.isLoading = false
                tab.hasError = true
                updateTabDot(tab)
                if (tab === current) updateChrome()
                val failing = request.url.toString()
                view.loadDataWithBaseURL(
                    failing,
                    errorPage(failing, error.description?.toString() ?: "Error"),
                    "text/html",
                    "utf-8",
                    failing
                )
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (tab !== current) return
                this@BrowserSheet.progress.progress = newProgress
                this@BrowserSheet.progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.INVISIBLE
            }

            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = params.createIntent()
                if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                return runCatching { fileChooser.launch(intent) }.isSuccess.also {
                    if (!it) fileCallback = null
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                exitFullscreen()
                val root = dialog?.window?.decorView as? ViewGroup ?: return callback.onCustomViewHidden()
                view.setBackgroundColor(Color.BLACK)
                root.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                fullscreenView = view
                fullscreenCallback = callback
            }

            override fun onHideCustomView() = exitFullscreen()

            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                recordConsole(tab, consoleMessage)
                return true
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

    private fun exitFullscreen() {
        val view = fullscreenView ?: return
        fullscreenView = null
        (view.parent as? ViewGroup)?.removeView(view)
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
    }

    // ------------------------------------------------------------------ downloads

    private fun startDownload(url: String, disposition: String?, mime: String?) {
        val host = Uri.parse(url).host
        val local = url.startsWith("http://") && (host == "localhost" || host == "127.0.0.1")
        if (!local && !url.startsWith("data:")) {
            if (url.startsWith("blob:")) toast("Downloads created by the page (blob:) are not supported yet.")
            else openExternal(url)
            return
        }
        pendingDownload = url
        saveDownload.launch(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime?.takeIf { it.contains('/') } ?: "application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, URLUtil.guessFileName(url, disposition, mime))
        )
    }

    private fun download(url: String, target: Uri) {
        val app = requireContext().applicationContext
        val cookies = CookieManager.getInstance().getCookie(url)
        Thread {
            val ok = runCatching {
                app.contentResolver.openOutputStream(target, "wt")!!.use { out ->
                    if (url.startsWith("data:")) {
                        val data = url.substringAfter(',')
                        out.write(
                            if (url.substringBefore(',').endsWith(";base64")) Base64.decode(data, Base64.DEFAULT)
                            else Uri.decode(data).toByteArray()
                        )
                    } else {
                        val connection = URL(url).openConnection() as HttpURLConnection
                        cookies?.let { connection.setRequestProperty("Cookie", it) }
                        connection.inputStream.use { it.copyTo(out) }
                    }
                }
            }.isSuccess
            android.os.Handler(app.mainLooper).post {
                Toast.makeText(app, if (ok) "Saved" else "Download failed", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun toast(message: String) = Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()

    private fun errorPage(url: String, reason: String): String {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        return "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>:root{color-scheme:light dark}body{font:16px system-ui,sans-serif;padding:28px;line-height:1.5}" +
            "h1{font-size:20px}code{word-break:break-all}a{display:inline-block;margin-top:14px;padding:10px 18px;" +
            "border-radius:10px;background:#0F766E;color:#fff;text-decoration:none;font-weight:600}</style></head><body>" +
            "<h1>Can't reach this page</h1><p><code>${esc(url)}</code></p><p>${esc(reason)}</p>" +
            "<p>Is the server still running? Check it in the Servers screen.</p><a href=\"${esc(url)}\">Try again</a></body></html>"
    }

    // ------------------------------------------------------------------ UI helpers

    private fun resolveColors(ctx: Context) {
        accent = MaterialColors.getColor(ctx, androidx.appcompat.R.attr.colorPrimary, accent)
        surface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurface, surface)
        onSurface = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOnSurface, onSurface)
        surfaceContainer = MaterialColors.getColor(
            ctx,
            com.google.android.material.R.attr.colorSurfaceContainer,
            withAlpha(onSurface, 18)
        )
        onSurfaceMuted = withAlpha(onSurface, 155)
    }

    private fun navButton(glyph: String, description: String, onClick: () -> Unit): TextView =
        TextView(requireContext()).apply {
            text = glyph
            contentDescription = description
            gravity = Gravity.CENTER
            setTextColor(onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setOnClickListener { onClick() }
        }

    private fun actionChip(label: String, onClick: () -> Unit): TextView =
        TextView(requireContext()).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(onSurface)
            gravity = Gravity.CENTER
            minHeight = dp(40f).toInt()
            setPadding(dp(12f).toInt(), 0, dp(12f).toInt(), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(10f)
                setColor(surfaceContainer)
            }
            setOnClickListener { onClick() }
        }

    private fun styleToggleChip(chip: TextView, active: Boolean, label: String, hasErrors: Boolean = false) {
        chip.text = label
        val bg = when {
            active -> accent
            hasErrors -> withAlpha(errorColor, 32)
            else -> surfaceContainer
        }
        val fg = when {
            active -> Color.WHITE
            hasErrors -> errorColor
            else -> onSurface
        }
        chip.background = GradientDrawable().apply {
            cornerRadius = dp(10f)
            setColor(bg)
        }
        chip.setTextColor(fg)
    }

    private fun chipParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { marginEnd = dp(6f).toInt() }

    private fun extractOrigin(url: String): String {
        val uri = Uri.parse(url)
        val scheme = uri.scheme ?: "http"
        val host = uri.host ?: "localhost"
        val port = if (uri.port != -1) ":${uri.port}" else ""
        return "$scheme://$host$port"
    }

    private fun hideKeyboard(v: View) {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun openExternal(url: String?) {
        if (url.isNullOrBlank()) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    companion object {
        private const val ARG_IDS = "ids"
        private const val ARG_TITLES = "titles"
        private const val ARG_URLS = "urls"
        private const val ARG_SELECT = "select"
        private const val SHEET_HEIGHT_FRACTION = 0.97f
        private const val MAX_CONSOLE_ENTRIES = 200
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val TAG = "browser"
        private const val STATE_HIDDEN = "hidden"
        // Desktop mode also lays pages out 1280 px wide; a user agent alone changes little.
        private const val DESKTOP_VIEWPORT_JS =
            "(function(){var m=document.querySelector('meta[name=viewport]');if(!m){m=document.createElement('meta');" +
                "m.name='viewport';document.head.appendChild(m)}m.content='width=1280'})()"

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