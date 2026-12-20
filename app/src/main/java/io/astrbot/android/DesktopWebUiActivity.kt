package io.astrbot.android

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.astrbot.android.core.LocalEndpoint
import io.astrbot.android.core.SecretRedactor
import io.astrbot.android.core.decideQrPanel
import io.astrbot.android.core.isQrCodeExpired
import io.astrbot.android.core.qrPageRelevantError
import io.astrbot.android.core.shouldLoadQrPageDesktopWebView
import io.astrbot.android.runtime.DesktopRepository
import io.astrbot.android.runtime.DesktopStore
import io.astrbot.android.runtime.LogCategory
import io.astrbot.android.runtime.NapCatRepository
import io.astrbot.android.runtime.NapCatStartStep
import io.astrbot.android.runtime.NapCatStore
import io.astrbot.android.runtime.RuntimeService
import io.astrbot.android.runtime.RuntimeStore
import kotlinx.coroutines.*

/**
 * Local noVNC client. Credentials stay out of URLs, browser storage and logs.
 * The recovery overlay stays visible until noVNC reports a real WebSocket/VNC
 * connection; a blank/black page therefore shows explicit status, retry and logs.
 */
class DesktopWebUiActivity : LocalizedActivity() {
    private var webView: WebView? = null
    private lateinit var webContainer: FrameLayout
    private var pendingBrowserState: Bundle? = null
    private lateinit var scale: BrowserScale
    private lateinit var progress: ProgressBar
    private lateinit var recovery: LinearLayout
    private lateinit var message: TextView
    private lateinit var retry: Button
    private lateinit var logsButton: Button
    private lateinit var exportButton: Button
    private lateinit var recoveryLogs: TextView
    private lateinit var qrPanel: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var qrStatus: TextView
    private lateinit var qrLogs: TextView
    private lateinit var qrViewDesktopButton: Button
    private lateinit var qrRefreshButton: Button
    private lateinit var qrDirectQqButton: Button
    private lateinit var directQqButton: Button
    private lateinit var qrToggleButton: Button
    private lateinit var toolbarToggle: TextView
    private lateinit var statusText: TextView
    private lateinit var successCard: LinearLayout
    private lateinit var successDetail: TextView
    private var qrImageStamp: Long = -1L
    private var preferDesktopView = false
    private var autoOpened = false
    private var loginHandled = false
    private var lastOnlineUin: String? = null
    private val napCatRepo by lazy { NapCatRepository(this) }
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            runCatching { RuntimeService.command(this, "export-diagnostics", sourceUri = uri.toString()) }
                .onFailure { toast(this, it.message ?: "导出诊断日志失败") }
            toast(this, "已开始导出诊断日志")
        }
    }
    private val endpoint = LocalEndpoint(6081)
    private var pageDeadline: Job? = null
    private var connectDeadline: Job? = null
    private var loading = false
    private var pageLoaded = false
    private var failure = false
    private var failureDetail = ""
    private var noVncState = "loading"
    private var noVncDetail = ""
    private var webMessagesSupported = false
    private var diagnosticsLoading = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scale = BrowserScale(this, "desktop")
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val foreground = android.graphics.Color.parseColor(if (dark) "#E9EBF1" else "#202536")
        val background = android.graphics.Color.parseColor(if (dark) "#1B1F28" else "#FFFFFF")
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; setBackgroundColor(background)
        }
        val toolbar = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        fun icon(label: String, drawable: Int, action: (ImageButton) -> Unit) = ImageButton(this).apply {
            contentDescription = label; setImageResource(drawable)
            imageTintList = android.content.res.ColorStateList.valueOf(foreground)
            val attribute = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, attribute, true)
            setBackgroundResource(attribute.resourceId); setPadding(dp(13), dp(13), dp(13), dp(13))
            setOnClickListener { action(this) }
            toolbar.addView(this, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        icon(AppText.get(R.string.ui_back), R.drawable.ic_back) { onBackPressedDispatcher.onBackPressed() }
        val heading = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heading.addView(TextView(this).apply {
            text = AppText.get(R.string.desktop_name); textSize = 16f; setTextColor(foreground)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        statusText = TextView(this).apply { text = endpoint.origin; textSize = 11f; setTextColor(foreground) }
        heading.addView(statusText)
        toolbar.addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbarToggle = TextView(this).apply {
            textSize = 13f; setTextColor(foreground); gravity = android.view.Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8)); visibility = View.GONE
            setOnClickListener {
                val napcat = NapCatStore.state.value
                val qrAvailable = runCatching { napCatRepo.qrCodeAvailable(qrStartThreshold(napcat)) }.getOrDefault(false)
                val visibility = decideQrPanel(napcat.onlineUin, qrAvailable, napcat.running, napcat.starting, preferDesktopView)
                preferDesktopView = when {
                    qrPanel.visibility == View.VISIBLE -> true
                    visibility.eligible -> false
                    else -> !preferDesktopView
                }
                updateRecovery()
            }
        }
        toolbar.addView(toolbarToggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        icon(AppText.get(R.string.ui_refresh), R.drawable.ic_restart) { refreshQrOrReconnect() }
        icon(AppText.get(R.string.ui_close), R.drawable.ic_close) { finish() }
        icon(AppText.get(R.string.ui_more_actions), R.drawable.ic_more) { anchor ->
            PopupMenu(this, anchor).apply {
                menu.add(0, 1, 0, AppText.get(R.string.ui_page_zoom_b29fc, scale.percent))
                menu.add(0, 2, 1, AppText.get(R.string.ui_open_in_browser))
                menu.add(0, 3, 2, "刷新二维码 / 重连 VNC")
                menu.add(0, 4, 3, "聚焦 QQ 登录窗口")
                menu.add(0, 5, 4, "查看诊断日志")
                menu.add(0, 6, 5, "导出诊断日志")
                setOnMenuItemClickListener {
                    when (it.itemId) {
                        1 -> webView?.let { scale.choose(it) }
                        2 -> openExternal(DesktopRepository.WEB_UI_URL)
                        3 -> refreshQrOrReconnect()
                        4 -> {
                            lifecycleScope.launch {
                                val result = runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-focus-window") }
                                if (result.isFailure) toast(this@DesktopWebUiActivity, result.exceptionOrNull()?.message ?: "QQ 登录窗口尚未出现")
                                reload()
                            }
                        }
                        5 -> showDiagnostics()
                        6 -> exportDiagnostics()
                    }
                    true
                }
                show()
            }
        }
        layout.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { visibility = View.GONE }
        layout.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))
        webContainer = FrameLayout(this)
        val content = webContainer
        recovery = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24)); setBackgroundColor(background)
        }
        message = TextView(this).apply { setTextColor(foreground); gravity = android.view.Gravity.CENTER; textSize = 15f }
        recovery.addView(message, LinearLayout.LayoutParams(-1, -2))
        recoveryLogs = TextView(this).apply {
            setTextColor(foreground); textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, dp(10), 0, dp(10)); maxLines = 20
        }
        recovery.addView(recoveryLogs, LinearLayout.LayoutParams(-1, -2))
        retry = Button(this).apply {
            setOnClickListener { retryAction() }
        }
        recovery.addView(retry, LinearLayout.LayoutParams(-2, -2))
        logsButton = Button(this).apply {
            text = "查看诊断日志"
            setOnClickListener { showDiagnostics() }
        }
        recovery.addView(logsButton, LinearLayout.LayoutParams(-2, -2))
        exportButton = Button(this).apply {
            text = "导出诊断日志"
            setOnClickListener { exportDiagnostics() }
        }
        recovery.addView(exportButton, LinearLayout.LayoutParams(-2, -2))
        directQqButton = Button(this).apply {
            text = "直接启动 QQ（不注入）"
            visibility = View.GONE
            setOnClickListener { startDirectQq() }
        }
        recovery.addView(directQqButton, LinearLayout.LayoutParams(-2, -2))
        qrToggleButton = Button(this).apply {
            text = "查看二维码"
            visibility = View.GONE
            setOnClickListener { preferDesktopView = false; updateRecovery() }
        }
        recovery.addView(qrToggleButton, LinearLayout.LayoutParams(-2, -2))
        // Headless NapCat.Shell writes its login QR to cache/qrcode.png; show it directly on this page.
        qrPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20)); setBackgroundColor(background)
        }
        qrPanel.addView(TextView(this).apply {
            text = "QQ 登录二维码"; textSize = 18f; setTextColor(foreground); gravity = android.view.Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(-1, -2))
        qrImage = ImageView(this).apply {
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.WHITE); setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        qrPanel.addView(qrImage, LinearLayout.LayoutParams(dp(260), dp(260)).apply { topMargin = dp(12) })
        qrStatus = TextView(this).apply {
            setTextColor(foreground); gravity = android.view.Gravity.CENTER; textSize = 13f; setPadding(0, dp(10), 0, dp(6))
        }
        qrPanel.addView(qrStatus, LinearLayout.LayoutParams(-1, -2))
        qrLogs = TextView(this).apply {
            setTextColor(foreground); textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE; maxLines = 20
        }
        qrPanel.addView(qrLogs, LinearLayout.LayoutParams(-1, -2))
        val qrButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER }
        qrRefreshButton = Button(this).apply {
            text = "刷新二维码"
            setOnClickListener { regenerateQr() }
        }
        qrButtons.addView(qrRefreshButton, LinearLayout.LayoutParams(-2, -2))
        qrDirectQqButton = Button(this).apply {
            text = "改用桌面 QQ"
            setOnClickListener { startDirectQq() }
        }
        qrButtons.addView(qrDirectQqButton, LinearLayout.LayoutParams(-2, -2))
        qrViewDesktopButton = Button(this).apply {
            text = "查看桌面"
            setOnClickListener { preferDesktopView = true; updateRecovery() }
        }
        qrButtons.addView(qrViewDesktopButton, LinearLayout.LayoutParams(-2, -2))
        qrPanel.addView(qrButtons, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        qrPanel.visibility = View.GONE
        content.addView(qrPanel, FrameLayout.LayoutParams(-1, -1))
        content.addView(recovery, FrameLayout.LayoutParams(-1, -1))
        successCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24)); setBackgroundColor(background)
        }
        successCard.addView(TextView(this).apply {
            text = "QQ 已登录"; textSize = 20f; setTextColor(foreground); gravity = android.view.Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(-1, -2))
        successDetail = TextView(this).apply {
            text = "登录成功，登录态已保存在本机；覆盖更新或重启后应自动恢复。\n如需查看 Ubuntu 桌面，请点击下方「查看桌面」。"
            textSize = 14f; setTextColor(foreground); gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        }
        successCard.addView(successDetail, LinearLayout.LayoutParams(-1, -2))
        val successButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER }
        successButtons.addView(Button(this).apply {
            text = "返回"
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(-2, -2))
        successButtons.addView(Button(this).apply {
            text = "查看桌面"
            setOnClickListener { preferDesktopView = true; updateRecovery() }
        }, LinearLayout.LayoutParams(-2, -2))
        successCard.addView(successButtons, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        successCard.visibility = View.GONE
        content.addView(successCard, FrameLayout.LayoutParams(-1, -1))
        layout.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(layout)
        autoOpened = intent.getBooleanExtra(EXTRA_AUTO_OPENED, false)
        preferDesktopView = false
        pendingBrowserState = savedInstanceState?.getBundle("browser")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    successCard.visibility == View.VISIBLE -> finish()
                    qrPanel.visibility == View.VISIBLE -> finish()
                    recovery.visibility != View.VISIBLE && webView?.canGoBack() == true -> webView?.goBack()
                    else -> finish()
                }
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DesktopStore.state.collect { state ->
                        if (!state.running) {
                            pageLoaded = false; loading = false; noVncState = "loading"; noVncDetail = ""
                            connectDeadline?.cancel(); webView?.stopLoading()
                        }
                        updateRecovery()
                    }
                }
                launch { RuntimeStore.state.collect { updateRecovery() } }
                launch { NapCatStore.state.collect { updateRecovery() } }
                launch {
                    while (isActive) {
                        delay(1000)
                        updateRecovery()
                    }
                }
            }
        }
        updateRecovery()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val view = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false
            webMessagesSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            if (webMessagesSupported) {
                WebViewCompat.addWebMessageListener(this, "CompanionNoVnc", setOf(endpoint.origin)) { _, message, sourceOrigin, isMainFrame, _ ->
                    if (isMainFrame && endpoint.acceptsNavigation(sourceOrigin.toString())) {
                        val data = message.data
                        if (data != null && data.length <= 512) {
                            val json = runCatching { org.json.JSONObject(data) }.getOrNull()
                            if (json != null) {
                                val state = json.optString("state")
                                val detail = json.optString("detail")
                                runOnUiThread {
                                    val current = this@DesktopWebUiActivity.webView?.url.orEmpty()
                                    if (endpoint.acceptsNavigation(current)) handleNoVncState(state, detail)
                                }
                            }
                        }
                    }
                }
            } else {
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onState(state: String, detail: String, origin: String, topFrame: Boolean) {
                        if (!topFrame || origin != endpoint.origin) return
                        runOnUiThread {
                            val current = this@DesktopWebUiActivity.webView?.url.orEmpty()
                            if (endpoint.acceptsNavigation(current)) handleNoVncState(state, detail)
                        }
                    }
                }, "CompanionNoVnc")
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (endpoint.acceptsNavigation(request.url.toString())) return false
                    if (request.isForMainFrame && request.hasGesture()) openExternal(request.url.toString())
                    return true
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (url != null && !endpoint.acceptsNavigation(url)) return
                    failure = false; failureDetail = ""; loading = true; pageLoaded = false
                    noVncState = "loading"; noVncDetail = ""
                    pageDeadline?.cancel(); connectDeadline?.cancel()
                    pageDeadline = lifecycleScope.launch {
                        delay(45000)
                        if (!pageLoaded && !failure) showFailure("noVNC 页面加载超时")
                    }
                    updateRecovery()
                }
                override fun onPageCommitVisible(view: WebView, url: String?) { committed(view) }
                override fun onPageFinished(view: WebView, url: String?) {
                    committed(view)
                    startConnectDeadline()
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) showFailure("页面加载失败：${error.description}")
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (request.isForMainFrame) showFailure("noVNC 返回 HTTP ${response.statusCode}")
                }
                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
                    handler.cancel(); showFailure("noVNC SSL 校验失败")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, value: Int) {
                    this@DesktopWebUiActivity.progress.progress = value
                    this@DesktopWebUiActivity.progress.visibility = if (value < 100 && !failure) View.VISIBLE else View.GONE
                }
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
            }
        }
        scale.attach(view)
        view.visibility = View.VISIBLE
        webContainer.addView(view, 0, FrameLayout.LayoutParams(-1, -1))
        return view
    }

    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val created = createWebView()
        webView = created
        pendingBrowserState?.let { state ->
            pendingBrowserState = null
            runCatching { created.restoreState(state) }
        }
        return created
    }

    private fun releaseWebView() {
        val view = webView ?: return
        webView = null
        pageDeadline?.cancel(); connectDeadline?.cancel()
        runCatching { view.stopLoading(); view.onPause()
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
        pageLoaded = false; loading = false; noVncState = "loading"; noVncDetail = ""
        failure = false; failureDetail = ""
        progress.visibility = View.GONE
    }

    private fun desktopViewNeeded(): Boolean {
        val napcat = NapCatStore.state.value
        return shouldLoadQrPageDesktopWebView(
            preferDesktop = preferDesktopView,
            napcatRunning = napcat.running,
            onlineUin = napcat.onlineUin,
            lifecycleStarted = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
        )
    }

    private fun syncWebView() {
        // Background state changes must never create/resume a WebView; STARTED-gated collectors
        // usually prevent this call, and this guard covers direct callbacks as well.
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (!desktopViewNeeded()) { releaseWebView(); return }
        val state = DesktopStore.state.value
        if (!state.running || !state.webUiReady) return
        ensureWebView()
        if (!pageLoaded && !loading && !failure) reload()
    }

    private fun committed(view: WebView) {
        if (failure || !endpoint.acceptsNavigation(view.url.orEmpty())) return
        pageLoaded = true; loading = false
        pageDeadline?.cancel()
        scale.apply(view)
        injectNoVncScript(view)
        updateRecovery()
    }

    private fun handleNoVncState(state: String, detail: String) {
        val normalized = state.lowercase().take(24)
        if (noVncState != normalized || noVncDetail != detail) {
            noVncState = normalized
            noVncDetail = detail.take(200)
            log("[noVNC] state=$normalized${if (noVncDetail.isNotBlank()) " detail=$noVncDetail" else ""}")
        }
        when (normalized) {
            "connected" -> {
                failure = false; failureDetail = ""; connectDeadline?.cancel()
                if (progress.visibility == View.VISIBLE) progress.visibility = View.GONE
            }
            "empty" -> {
                failure = false; failureDetail = ""
            }
            "error" -> showFailure("noVNC 连接失败：${detail.take(180).ifBlank { "未知错误" }}")
            "auth", "connecting", "loading" -> Unit
        }
        updateRecovery()
    }

    private fun injectNoVncScript(view: WebView) {
        val password = runCatching { DesktopRepository(this).password() }.getOrNull()
        if (password == null) {
            showFailure("VNC 密码文件缺失或不可读，请返回 QQ 页面重启桌面")
            return
        }
        view.evaluateJavascript("""
            (() => {
                const password = ${org.json.JSONObject.quote(password)};
                const report = (state, detail) => {
                    if (window.top !== window) return;
                    try {
                        if (window.CompanionNoVnc && typeof window.CompanionNoVnc.postMessage === 'function') {
                            window.CompanionNoVnc.postMessage(JSON.stringify({state, detail: detail || ''}));
                        } else if (window.CompanionNoVnc && typeof window.CompanionNoVnc.onState === 'function') {
                            window.CompanionNoVnc.onState(state, detail || '', window.location.origin, true);
                        }
                    } catch (_) {}
                };
                if (window.__companionNoVncTimer) clearInterval(window.__companionNoVncTimer);
                window.__companionNoVncAuthSince = 0;
                const fill = () => {
                    const input = document.getElementById('noVNC_password_input');
                    const button = document.getElementById('noVNC_credentials_button');
                    const dialog = document.getElementById('noVNC_credentials_dlg');
                    if (!input || !button || !dialog?.classList.contains('noVNC_open')) return false;
                    if (input.value !== password) input.value = password;
                    input.dispatchEvent(new Event('input', {bubbles: true}));
                    button.click();
                    return true;
                };
                const tick = () => {
                    try {
                        const errorEl = document.querySelector('.noVNC_status_error');
                        const errorText = errorEl && errorEl.offsetParent !== null ? (errorEl.textContent || '').trim() : '';
                        if (errorText) { report('error', errorText.slice(0, 180)); return; }
                        if (fill()) {
                            if (!window.__companionNoVncAuthSince) window.__companionNoVncAuthSince = Date.now();
                            if (Date.now() - window.__companionNoVncAuthSince > 15000) {
                                report('error', 'VNC 密码认证超时，请重试');
                                return;
                            }
                            report('auth', '正在自动填写 VNC 密码');
                            return;
                        }
                        window.__companionNoVncAuthSince = 0;
                        const canvas = document.querySelector('canvas');
                        if (canvas && canvas.width > 0 && canvas.height > 0 &&
                            canvas.offsetWidth > 0 && canvas.offsetHeight > 0) {
                            let hasFrame = false;
                            try {
                                const probe = document.createElement('canvas');
                                probe.width = 32; probe.height = 32;
                                const ctx = probe.getContext('2d', {willReadFrequently: true});
                                ctx.drawImage(canvas, 0, 0, 32, 32);
                                const data = ctx.getImageData(0, 0, 32, 32).data;
                                let lit = 0;
                                for (let i = 0; i < data.length; i += 4) {
                                    if (data[i + 3] > 0 && (data[i] + data[i + 1] + data[i + 2]) > 18) {
                                        if (++lit >= 6) { hasFrame = true; break; }
                                    }
                                }
                            } catch (_) { hasFrame = false; }
                            if (hasFrame) {
                                report('connected', '');
                                if (window.__companionNoVncTimer) { clearInterval(window.__companionNoVncTimer); window.__companionNoVncTimer = null; }
                                return;
                            }
                            report('empty', '画面尚未渲染，请稍候或点击重试');
                            return;
                        }
                        const status = document.getElementById('noVNC_status');
                        report('connecting', ((status && status.textContent) || '正在连接 VNC 桌面').trim().slice(0, 140));
                    } catch (e) {
                        report('error', String(e));
                    }
                };
                window.__companionNoVncTimer = setInterval(tick, 1000);
                tick();
            })();
        """.trimIndent(), null)
    }

    private fun startConnectDeadline() {
        if (failure || noVncState == "connected") return
        connectDeadline?.cancel()
        connectDeadline = lifecycleScope.launch {
            delay(25000)
            if (!failure && noVncState != "connected") {
                val message = if (noVncState == "empty") {
                    "noVNC 已连接，但画面尚未渲染（等待超时），请点击重试"
                } else {
                    "noVNC 连接超时：页面已加载但未建立 VNC 连接（${noVncDetail.ifBlank { noVncState }}）"
                }
                showFailure(message)
            }
        }
    }

    private fun reload() {
        pageDeadline?.cancel(); connectDeadline?.cancel()
        failure = false; failureDetail = ""; pageLoaded = false; loading = false
        noVncState = "loading"; noVncDetail = ""
        val state = DesktopStore.state.value
        val view = webView ?: if (desktopViewNeeded()) ensureWebView() else null
        if (state.running && state.webUiReady && view != null) {
            loading = true
            view.loadUrl(DesktopRepository.WEB_UI_URL)
        }
        updateRecovery()
    }

    private fun showFailure(detail: String? = null) {
        failure = true
        failureDetail = detail ?: AppText.get(R.string.desktop_unavailable)
        loading = false; pageLoaded = false
        pageDeadline?.cancel(); connectDeadline?.cancel()
        progress.visibility = View.GONE
        log("[noVNC] failure: $failureDetail")
        updateRecovery()
    }

    private fun retryAction() {
        val state = DesktopStore.state.value
        val napcat = NapCatStore.state.value
        val manager = RuntimeStore.state.value
        val relevantError = qrPageRelevantError(napcat.error, manager.error, manager.problem?.operation,
            napcat.running, napcat.onlineUin, state.configuration.installed)
        lifecycleScope.launch {
            when {
                napcat.starting || napcat.busy -> runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-stop") }
                relevantError != null && !napcat.running && state.configuration.installed ->
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity,
                        if (napcat.configuration.injected) "napcat-restart" else "napcat-oneclick") }
                !state.running -> runCatching { RuntimeService.command(this@DesktopWebUiActivity, "desktop-start") }
                state.error != null -> {
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity, "desktop-stop") }
                    runCatching { RuntimeService.command(this@DesktopWebUiActivity, "desktop-start") }
                }
                !state.webUiReady -> {
                    // Readiness monitor is still waiting for Xvfb/x11vnc/noVNC; retry the page once ready.
                    reload()
                }
                !napcat.running -> runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-start") }
                napcat.onlineUin.isNullOrBlank() -> runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-refresh-qr") }
                else -> {
                    if (!napcat.qrCodeReady) runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-focus-window") }
                    reload()
                }
            }
        }
    }

    private fun qrStartThreshold(napcat: io.astrbot.android.runtime.NapCatState): Long =
        napcat.lastStartAtMillis.takeIf { it > 0L } ?: napcat.startStartedAtMillis

    private fun refreshQrOrReconnect() {
        val napcat = NapCatStore.state.value
        if (napcat.running && napcat.onlineUin.isNullOrBlank()) regenerateQr() else reload()
    }

    private fun regenerateQr() {
        val napcat = NapCatStore.state.value
        if (!napcat.running || !napcat.onlineUin.isNullOrBlank()) {
            if (!napcat.onlineUin.isNullOrBlank()) toast(this, "当前已登录，无需刷新登录二维码")
            else reload()
            return
        }
        qrImageStamp = -1L
        qrImage.setImageDrawable(null)
        qrStatus.text = "正在重新生成二维码…"
        preferDesktopView = false
        lifecycleScope.launch {
            val result = runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-refresh-qr") }
            if (result.isFailure) toast(this@DesktopWebUiActivity, result.exceptionOrNull()?.message ?: "刷新二维码失败")
            else toast(this@DesktopWebUiActivity, "正在重启 NapCat 重新生成二维码…")
            updateRecovery()
        }
    }

    private fun startDirectQq() {
        lifecycleScope.launch {
            val result = runCatching { RuntimeService.command(this@DesktopWebUiActivity, "napcat-direct-qq") }
            if (result.isFailure) {
                toast(this@DesktopWebUiActivity, result.exceptionOrNull()?.message ?: "启动桌面 QQ 失败")
            } else {
                preferDesktopView = true
                toast(this@DesktopWebUiActivity, "已切到桌面 QQ 登录（不注入）；其 HOME 与 NapCat 独立、登录态不共享，切回 NapCat 后仍需重新扫码")
            }
            updateRecovery()
        }
    }

    private fun updateQrPanel(napcat: io.astrbot.android.runtime.NapCatState): Boolean {
        val since = qrStartThreshold(napcat)
        val fileModified = runCatching { napCatRepo.qrCodeModifiedAt() }.getOrDefault(0L)
        val qrAvailable = runCatching { napCatRepo.qrCodeAvailable(since) }.getOrDefault(false)
        val visibility = decideQrPanel(napcat.onlineUin, qrAvailable, napcat.running, napcat.starting, preferDesktopView)
        val show = visibility.showQr
        val headlessWaiting = napcat.running && !visibility.loggedIn
        qrPanel.visibility = if (show) View.VISIBLE else View.GONE
        qrToggleButton.visibility = if (visibility.showToggle) View.VISIBLE else View.GONE
        toolbarToggle.visibility = if (visibility.eligible || headlessWaiting) View.VISIBLE else View.GONE
        toolbarToggle.text = when {
            show -> "查看桌面"
            visibility.eligible -> "查看二维码"
            headlessWaiting && preferDesktopView -> "返回二维码状态"
            headlessWaiting -> "查看桌面"
            else -> "查看桌面"
        }
        if (!show) return false
        val modified = maxOf(fileModified, napcat.qrCodeModifiedAt)
        val expired = !visibility.loggedIn && (napcat.qrExpired ||
            isQrCodeExpired(modified, System.currentTimeMillis()))
        val file = runCatching { napCatRepo.qrCodeFile }.getOrNull()
        if (expired) {
            qrImage.setImageDrawable(null)
            qrImage.visibility = View.GONE
            qrImageStamp = -1L
        } else {
            qrImage.visibility = View.VISIBLE
            if (file != null && file.isFile) {
                val stamp = (file.lastModified() shl 20) xor file.length()
                if (stamp != qrImageStamp) {
                    val bitmap = runCatching { android.graphics.BitmapFactory.decodeFile(file.path) }.getOrNull()
                    if (bitmap != null) {
                        qrImage.setImageBitmap(bitmap)
                        qrImageStamp = stamp
                    }
                }
            }
        }
        val elapsed = if (napcat.starting && napcat.startStartedAtMillis > 0L)
            ((System.currentTimeMillis() - napcat.startStartedAtMillis) / 1000L).coerceAtLeast(0L) else 0L
        val ageSec = if (modified > 0L) ((System.currentTimeMillis() - modified) / 1000L).coerceAtLeast(0L) else 0L
        qrStatus.text = when {
            napcat.starting -> "正在启动：${napCatStartStepLabel(napcat.startStep)} · 已用 ${elapsed}s / 上限 120 秒\n" +
                "NapCat.Shell 为无窗口模式：Ubuntu 桌面不会出现 QQ 登录窗口，二维码将在本页显示。"
            expired -> "二维码已过期（${ageSec}s 前生成）。NapCat.Shell 无窗口模式，桌面不会显示二维码；" +
                "请点击「重新生成二维码」获取新的二维码。"
            napcat.qrScanned -> "二维码已被扫描，请在手机 QQ 上确认登录…（未确认前不会变为已登录；过期后请刷新二维码）"
            else -> {
                val savedLogin = runCatching { napCatRepo.hasSavedLoginState() }.getOrDefault(false)
                if (savedLogin) {
                    "NapCat.Shell 为无窗口模式：Ubuntu 桌面不会出现 QQ 登录窗口，二维码只在本页显示。\n" +
                        "检测到已保存的登录态，正在尝试自动恢复；若 QQ 侧会话已过期或长时间仍需扫码，请点击「重新生成二维码」重新登录。"
                } else {
                    "NapCat.Shell 为无窗口模式：Ubuntu 桌面不会出现 QQ 登录窗口，二维码只在本页显示。\n" +
                        "未检测到已保存的登录态，需要重新扫码登录；请用手机 QQ 扫描上方二维码并确认。"
                }
            }
        }
        qrRefreshButton.text = if (expired) "重新生成二维码" else "刷新二维码"
        qrRefreshButton.isEnabled = napcat.running && !napcat.busy && !napcat.starting
        qrDirectQqButton.isEnabled = !napcat.busy && !napcat.starting
        qrLogs.text = napcat.recentLog.takeLast(20).joinToString("\n")
        return true
    }

    private fun updateRecovery() {
        val state = DesktopStore.state.value
        val napcat = NapCatStore.state.value
        val manager = RuntimeStore.state.value
        val loggedIn = !napcat.onlineUin.isNullOrBlank()
        if (!loggedIn && !lastOnlineUin.isNullOrBlank()) {
            // A new login flow starts from a logged-out state: reset explicit desktop preference.
            preferDesktopView = false
            loginHandled = false
        }
        lastOnlineUin = napcat.onlineUin
        if (loggedIn && !preferDesktopView) {
            // Login success never auto-opens the empty Ubuntu desktop/noVNC WebView.
            releaseWebView()
            qrPanel.visibility = View.GONE
            if (autoOpened) {
                if (!loginHandled) {
                    loginHandled = true
                    toast(this, "QQ 已登录")
                    finish()
                }
                return
            }
            successCard.visibility = View.VISIBLE
            recovery.visibility = View.GONE
            qrToggleButton.visibility = View.GONE
            toolbarToggle.visibility = View.VISIBLE
            toolbarToggle.text = "查看桌面"
            statusText.text = "QQ 已登录"
            return
        }
        successCard.visibility = View.GONE
        val relevantError = qrPageRelevantError(napcat.error, manager.error, manager.problem?.operation,
            napcat.running, napcat.onlineUin, state.configuration.installed)
        val busy = state.busy || napcat.busy || manager.busy
        val desktopStarting = state.running && !state.webUiReady && state.error == null
        val showQr = updateQrPanel(napcat)
        val headlessWaiting = napcat.running && napcat.onlineUin.isNullOrBlank() && !preferDesktopView
        // Logged-in NapCat in explicit desktop view must not be covered by stale/unrelated manager errors.
        val shouldShow = !showQr && (!state.configuration.installed || !state.running || !state.webUiReady || state.error != null ||
            failure || noVncState != "connected" || !napcat.running || napcat.starting || relevantError != null ||
            headlessWaiting || (manager.executing && !napcat.running))
        recovery.visibility = if (shouldShow) View.VISIBLE else View.GONE
        syncWebView()
        val elapsed = if (napcat.starting && napcat.startStartedAtMillis > 0L)
            ((System.currentTimeMillis() - napcat.startStartedAtMillis) / 1000L).coerceAtLeast(0L)
        else if (manager.executing && manager.operationStartedAtMillis > 0L)
            ((System.currentTimeMillis() - manager.operationStartedAtMillis) / 1000L).coerceAtLeast(0L) else 0L
        val runningSec = if (napcat.running && napcat.lastStartAtMillis > 0L)
            ((System.currentTimeMillis() - napcat.lastStartAtMillis) / 1000L).coerceAtLeast(0L) else 0L
        val qrAvailableNow = runCatching { napCatRepo.qrCodeAvailable(qrStartThreshold(napcat)) }.getOrDefault(false)
        message.text = when {
            relevantError != null -> "启动失败：$relevantError"
            !state.configuration.installed -> AppText.get(R.string.desktop_install_first)
            napcat.starting -> "正在启动 Linux QQ 与 NapCat：${napCatStartStepLabel(napcat.startStep)} · 已用 ${elapsed}s（上限 120 秒）\n" +
                "NapCat.Shell 为无窗口模式：Ubuntu 桌面不会出现 QQ 登录窗口，二维码将在本 App 二维码页显示。"
            napcat.running && napcat.onlineUin.isNullOrBlank() && !qrAvailableNow && !showQr ->
                "NapCat.Shell 正在运行（无窗口模式）。Ubuntu 桌面不会显示 QQ 登录窗口，二维码只会显示在本 App 二维码页。\n" +
                    "正在等待 NapCat 生成 cache/qrcode.png（已运行 ${runningSec}s）；若长时间未生成或提示失败，" +
                    "可点击「直接启动 QQ（不注入）」在 Ubuntu 桌面显示官方 QQ 登录窗口（其 HOME 与 NapCat 独立、登录态不共享），" +
                    "扫码后再回 QQ 页点「重新注入 NapCat 并启动」，NapCat 仍需在二维码页重新扫码。"
            manager.executing && !napcat.running -> manager.phase.ifBlank { "正在处理 QQ / NapCat 启动…" } +
                if (elapsed > 0L) " · 已用 ${elapsed}s" else ""
            !state.running -> AppText.get(R.string.ui_stopped)
            state.error != null -> "${AppText.get(R.string.desktop_unavailable)}（${state.error}）"
            desktopStarting -> "桌面启动中：等待 Xvfb / x11vnc 5920 / noVNC 6081 全部就绪…"
            !state.webUiReady -> "等待桌面服务就绪…"
            failure -> failureDetail.ifBlank { AppText.get(R.string.desktop_unavailable) }
            noVncState == "error" -> "noVNC 连接失败：${noVncDetail.ifBlank { "未知错误" }}"
            noVncState == "auth" -> "正在自动填写 VNC 密码…"
            noVncState == "empty" -> "noVNC 已连接，画面尚未渲染…请稍候或点击重试"
            noVncState != "connected" -> "noVNC 连接中… ${noVncDetail}".trim()
            !napcat.running -> "QQ 尚未运行，请点击重试启动 QQ，或使用“直接启动 QQ（不注入）”。"
            else -> "NapCat 已运行（无窗口模式），桌面不会显示 QQ 登录窗口；请返回二维码页查看登录二维码。"
        }
        directQqButton.visibility = if (state.configuration.qqInstalled && !napcat.starting &&
            (napcat.running || napcat.error != null || !state.configuration.installed || napcat.qrExpired)) View.VISIBLE else View.GONE
        directQqButton.isEnabled = !busy && !napcat.starting
        val recent = if (napcat.starting || relevantError != null || !napcat.running) napcat.recentLog.takeLast(20) else emptyList()
        recoveryLogs.text = recent.joinToString("\n")
        recoveryLogs.visibility = if (recent.isNotEmpty()) View.VISIBLE else View.GONE
        retry.text = when {
            napcat.starting || napcat.busy -> "取消启动"
            relevantError != null && !napcat.running -> "重试启动"
            !state.running -> AppText.get(R.string.desktop_start)
            desktopStarting -> "桌面启动中"
            state.error != null -> "重启桌面"
            !state.webUiReady -> "等待桌面就绪"
            !napcat.running -> "启动 QQ"
            napcat.onlineUin.isNullOrBlank() -> "刷新二维码"
            else -> AppText.get(R.string.ui_refresh)
        }
        retry.isEnabled = when {
            napcat.starting || napcat.busy -> true
            else -> state.configuration.installed && !busy && !state.paused && !desktopStarting
        }
        statusText.text = buildString {
            append("noVNC: ")
            append(when (noVncState) {
                "connected" -> "已连接"
                "auth" -> "认证中"
                "error" -> "连接失败"
                "empty" -> "已连接（画面未渲染）"
                else -> if (state.webUiReady) "连接中" else "等待桌面"
            })
            append(" · NapCat: ")
            append(when {
                napcat.starting -> "启动中(${napCatStartStepLabel(napcat.startStep)})"
                napcat.running && !napcat.onlineUin.isNullOrBlank() -> "已登录"
                napcat.running && napcat.qrCodeReady -> "运行中·二维码就绪"
                napcat.running -> "运行中"
                else -> "未运行"
            })
            append(" · 桌面: "); append(if (state.webUiReady) "就绪" else "启动中")
        }
    }

    private fun exportDiagnostics() {
        runCatching { exportLauncher.launch("astrbot-diagnostics.zip") }
            .onFailure { toast(this, it.message ?: "无法打开导出位置") }
    }

    companion object {
        const val EXTRA_AUTO_OPENED = "autoOpened"
    }

    private fun showDiagnostics() {
        if (diagnosticsLoading) return
        diagnosticsLoading = true
        logsButton.isEnabled = false
        val state = noVncState
        val detail = noVncDetail
        lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) {
                val desktopLogs = runCatching { DesktopRepository(this@DesktopWebUiActivity).diagnosticTail() }.getOrDefault("")
                val napcatLogs = runCatching { NapCatRepository(this@DesktopWebUiActivity).diagnosticTail() }.getOrDefault("")
                limitUtf8(SecretRedactor.redact(buildString {
                    append("noVNC 状态: "); append(state); if (detail.isNotBlank()) { append(" · "); append(detail) }
                    append("\n"); append(desktopLogs); append("\n"); append(napcatLogs)
                }), 32 * 1024)
            }
            diagnosticsLoading = false
            logsButton.isEnabled = true
            if (isFinishing || isDestroyed) return@launch
            android.app.AlertDialog.Builder(this@DesktopWebUiActivity)
                .setTitle("二维码诊断日志")
                .setMessage(logs.ifBlank { "暂无日志" })
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制") { _, _ ->
                    runCatching {
                        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .setPrimaryClip(ClipData.newPlainText("diagnostics", logs))
                        toast(this@DesktopWebUiActivity, "已复制诊断日志")
                    }
                }
                .show()
        }
    }

    private fun limitUtf8(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        return String(bytes, bytes.size - maxBytes, maxBytes, Charsets.UTF_8)
    }

    private fun log(line: String) {
        runCatching { RuntimeStore.log(this, LogCategory.DESKTOP).append(line) }
    }

    private fun openExternal(url: String) {
        if (Uri.parse(url).scheme !in setOf("http", "https")) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView?.let { view -> outState.putBundle("browser", Bundle().also { view.saveState(it) }) }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() { super.onStart(); webView?.resumeTimers() }
    override fun onStop() { webView?.pauseTimers(); webView?.onPause(); super.onStop() }
    override fun onPause() { CookieManager.getInstance().flush(); webView?.onPause(); super.onPause() }
    override fun onResume() { super.onResume(); webView?.onResume() }
    override fun onDestroy() {
        pageDeadline?.cancel(); connectDeadline?.cancel()
        releaseWebView()
        super.onDestroy()
    }
}
